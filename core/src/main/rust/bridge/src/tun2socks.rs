//! Android VpnService TUN data plane powered by `meow-lwip` (`NetStack`) and
//! `meow-tunnel`.
//!
//! Reads raw IP packets from the detached Android TUN `fd` via epoll (`AsyncFd`),
//! hijacks UDP/TCP port 53 DNS in-process through `meow_dns::DnsServer::handle_query`,
//! terminates TCP/UDP through `meow-lwip`, tags flows with owning Android app UID /
//! package name, and dispatches directly into `meow-tunnel`.

use crate::logging::{emit_app_log, LogLevel};
use crate::protect;
use crate::state;
use futures::{SinkExt, StreamExt};
use meow_common::{AdapterType, ConnType, Metadata, Network, ProxyConn, ProxyPacketConn};
use meow_dns::{DnsServer, HostsOverride};
use meow_proxy::group::{prime_udp_selection_shape, UdpSelectionLease};
use parking_lot::Mutex;
use std::collections::HashMap;
use std::io;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::os::raw::c_void;
use std::os::unix::io::RawFd;
use std::pin::Pin;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, OnceLock};
use std::task::{Context, Poll};
use std::time::{Duration, Instant};
use tokio::io::unix::AsyncFd;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, Interest, ReadBuf};
use tokio::sync::{mpsc, watch, Notify, Semaphore};
use tokio::task::{JoinHandle, JoinSet};
use tracing::{debug, warn};

const TUN_MTU: u16 = 9000;
const TUN_STOP_TIMEOUT: Duration = Duration::from_secs(3);
const FLOW_ABORT_TIMEOUT: Duration = Duration::from_millis(500);
const CORE_TEARDOWN_WAIT: Duration = Duration::from_secs(5);
const EGRESS_QUEUE_CAP: usize = 512;
const EGRESS_WRITE_WAIT: Duration = Duration::from_millis(200);
const DNS_BURST_CAP: usize = 256;
const DNS_TASK_TIMEOUT: Duration = Duration::from_secs(5);
const TCP_DNS_IDLE_TIMEOUT: Duration = Duration::from_secs(10);
const MAX_UDP_FLOWS: usize = 512;
const UDP_FLOW_QUEUE: usize = 64;

type UdpMsg = (Vec<u8>, SocketAddr, SocketAddr);
type FlowKey = (SocketAddr, SocketAddr);
type FlowTasks = Arc<Mutex<Vec<JoinHandle<()>>>>;

struct UdpFlowEntry {
    tx: mpsc::Sender<Vec<u8>>,
    last_activity: Arc<AtomicU64>,
}

fn activity_ms() -> u64 {
    static START: OnceLock<Instant> = OnceLock::new();
    START.get_or_init(Instant::now).elapsed().as_millis() as u64
}

struct PacketConnCloseGuard(Arc<dyn ProxyPacketConn>);

impl Drop for PacketConnCloseGuard {
    fn drop(&mut self) {
        let _ = self.0.close();
    }
}

struct TunSession {
    stop_flag: Arc<AtomicBool>,
    stop_notify: Arc<Notify>,
    task: JoinHandle<()>,
}

static ACTIVE_SESSION: Mutex<Option<TunSession>> = Mutex::new(None);

/// Serializes lwIP core generations: lwIP's netif and PCB lists are process-global,
/// so a successor `NetStack` must wait until the previous core's `core_done` fires.
static PREVIOUS_CORE: tokio::sync::Mutex<Option<watch::Receiver<bool>>> =
    tokio::sync::Mutex::const_new(None);

#[derive(Debug, Clone, Copy)]
pub struct DnsHijackRule {
    /// `None` means `0.0.0.0` (hijack all port-53 traffic regardless of destination IP).
    /// `Some(ip)` hijacks only queries addressed to `ip:53`.
    target: Option<IpAddr>,
}

impl DnsHijackRule {
    pub fn parse(dns: &str) -> Self {
        match dns.trim().parse::<IpAddr>() {
            Ok(ip) if ip.is_unspecified() => Self { target: None },
            Ok(ip) => Self { target: Some(ip) },
            Err(_) => Self { target: None },
        }
    }

    pub fn matches(self, dst_ip: IpAddr, dst_port: u16) -> bool {
        if dst_port != 53 {
            return false;
        }
        match self.target {
            None => true,
            Some(target) => target == dst_ip,
        }
    }
}

/// RAII wrapper guaranteeing a detached Android TUN fd is ALWAYS closed on every
/// exit path (normal stop, fatal fd error, task abort, or panic) so leaked fds
/// can never block future `VpnService.Builder.establish()` calls.
struct OwnedFd(RawFd);

impl Drop for OwnedFd {
    fn drop(&mut self) {
        if self.0 >= 0 {
            unsafe {
                libc::close(self.0);
            }
        }
    }
}

/// Canonical IP addresses assigned to the local Android TUN interface
/// (e.g. `172.19.0.1` from `"172.19.0.1/30"`). Packets originating from these
/// addresses belong to local Android apps and are marked `Metadata::local_origin`
/// so `DirectAdapter`'s `allow-inbound-loopback` / `disallow-inbound-private`
/// guards exempt device-local traffic while still guarding forwarded hotspot clients.
#[derive(Debug, Clone)]
struct LocalTunAddrs {
    addrs: Vec<IpAddr>,
}

impl LocalTunAddrs {
    fn parse(gateway: &str) -> Self {
        let addrs = gateway
            .split(',')
            .filter_map(|entry| {
                let raw = entry.trim().split('/').next()?.trim();
                raw.parse::<IpAddr>().ok().map(|ip| ip.to_canonical())
            })
            .collect();
        Self { addrs }
    }

    fn is_local_origin(&self, src_ip: IpAddr) -> bool {
        if self.addrs.is_empty() {
            return true;
        }
        self.addrs.contains(&src_ip.to_canonical())
    }
}

pub fn start(fd: RawFd, gateway: &str, dns: &str) -> Result<(), String> {
    // Stop any previous session before taking ownership of the new fd.
    stop();

    if fd < 0 {
        return Err(format!("invalid TUN fd: {fd}"));
    }
    let owned_fd = OwnedFd(fd);
    if let Err(e) = set_nonblocking(owned_fd.0) {
        return Err(format!("set TUN fd nonblocking failed: {e}"));
    }

    let local_tun = LocalTunAddrs::parse(gateway);
    let dns_rule = DnsHijackRule::parse(dns);
    let stop_flag = Arc::new(AtomicBool::new(false));
    let stop_notify = Arc::new(Notify::new());

    let sf = Arc::clone(&stop_flag);
    let sn = Arc::clone(&stop_notify);
    let task = state::runtime().spawn(async move {
        let fd_val = owned_fd.0;
        emit_app_log(
            LogLevel::Info,
            format!("[APP] TUN started (fd={fd_val}, mtu={TUN_MTU}, dns_hijack={dns_rule:?})"),
        );
        let result = run_tun(fd_val, local_tun, dns_rule, Arc::clone(&sf), sn).await;
        // Close the detached fd only after epoll reader and writer have fully exited.
        drop(owned_fd);
        match result {
            Ok(()) => {
                emit_app_log(LogLevel::Info, "[APP] TUN stopped");
                if !sf.load(Ordering::SeqCst) {
                    protect::notify_tun_stopped("TUN stopped unexpectedly");
                }
            }
            Err(e) => {
                let msg = format!("TUN exited with error: {e}");
                emit_app_log(LogLevel::Warning, format!("[APP] {msg}"));
                if !sf.load(Ordering::SeqCst) {
                    protect::notify_tun_stopped(&msg);
                }
            }
        }
    });

    *ACTIVE_SESSION.lock() = Some(TunSession {
        stop_flag,
        stop_notify,
        task,
    });
    Ok(())
}

pub fn stop() {
    let session = ACTIVE_SESSION.lock().take();
    let Some(mut session) = session else {
        return;
    };
    session.stop_flag.store(true, Ordering::SeqCst);
    session.stop_notify.notify_waiters();

    if tokio::runtime::Handle::try_current().is_ok() {
        return;
    }
    state::runtime().block_on(async move {
        if tokio::time::timeout(TUN_STOP_TIMEOUT, &mut session.task)
            .await
            .is_err()
        {
            emit_app_log(LogLevel::Warning, "[APP] TUN stop timed out; aborting task");
            session.task.abort();
            let _ = tokio::time::timeout(Duration::from_millis(300), session.task).await;
        }
    });
}

fn set_nonblocking(fd: RawFd) -> io::Result<()> {
    let flags = unsafe { libc::fcntl(fd, libc::F_GETFL) };
    if flags < 0 || unsafe { libc::fcntl(fd, libc::F_SETFL, flags | libc::O_NONBLOCK) } < 0 {
        return Err(io::Error::last_os_error());
    }
    Ok(())
}

/// Aborts a spawned task if dropped before being explicitly joined, guaranteeing
/// `lwip_handle` (and its `NetStack` ownership) can never leak when `stop()` aborts `run_tun`.
struct AbortOnDrop<T>(Option<JoinHandle<T>>);

impl<T> AbortOnDrop<T> {
    fn new(handle: JoinHandle<T>) -> Self {
        Self(Some(handle))
    }

    fn take(&mut self) -> Option<JoinHandle<T>> {
        self.0.take()
    }
}

impl<T> Drop for AbortOnDrop<T> {
    fn drop(&mut self) {
        if let Some(handle) = self.0.take() {
            handle.abort();
        }
    }
}

struct FlowTasksGuard(FlowTasks);

impl Drop for FlowTasksGuard {
    fn drop(&mut self) {
        for task in self.0.lock().drain(..) {
            task.abort();
        }
    }
}

async fn run_tun(
    fd: RawFd,
    local_tun: LocalTunAddrs,
    dns_rule: DnsHijackRule,
    stop_flag: Arc<AtomicBool>,
    stop_notify: Arc<Notify>,
) -> io::Result<()> {
    let (mut stack, mut tcp_listener, udp_socket, done_rx) = {
        let mut prev = PREVIOUS_CORE.lock().await;
        if let Some(mut rx) = prev.take() {
            let _ = tokio::time::timeout(CORE_TEARDOWN_WAIT, rx.wait_for(|done| *done)).await;
        }
        let (stack, tcp_listener, udp_socket) =
            lwip::NetStack::with_mtu(TUN_MTU).map_err(|e| io::Error::other(e.to_string()))?;
        let done_rx = stack.core_done();
        *prev = Some(done_rx.clone());
        (stack, tcp_listener, udp_socket, done_rx)
    };

    // Register one AsyncFd with both READABLE and WRITABLE interests so reader
    // and writer tasks share epoll readiness cleanly without spinning/dropping on EAGAIN.
    // SAFETY: `fd` stays open until `tun_reader_guard` and `tun_writer_guard` finish.
    let tun_fd = Arc::new(
        unsafe { AsyncFd::register_with_interest(fd, Interest::READABLE | Interest::WRITABLE) }
            .map_err(|e| {
                warn!("tun: AsyncFd register failed: {e}");
                io::Error::other(e.to_string())
            })?,
    );

    let (udp_write, mut udp_read) = udp_socket.split();
    let (udp_reply_tx, mut udp_reply_rx) = mpsc::channel::<UdpMsg>(512);
    let (stack_ingress_tx, mut stack_ingress_rx) = mpsc::channel::<Vec<u8>>(512);
    let (egress_tx, mut egress_rx) = mpsc::channel::<Vec<u8>>(EGRESS_QUEUE_CAP);
    let dns_sem = Arc::new(Semaphore::new(DNS_BURST_CAP));
    let flow_tasks: FlowTasks = Arc::new(Mutex::new(Vec::new()));
    let _flow_guard = FlowTasksGuard(Arc::clone(&flow_tasks));
    let fatal_write_err: Arc<Mutex<Option<io::Error>>> = Arc::new(Mutex::new(None));

    let egress_tx_lwip = egress_tx.clone();
    let udp_reply_tx_lwip = udp_reply_tx.clone();
    let flow_tasks_lwip = Arc::clone(&flow_tasks);
    let flow_tasks_dns = Arc::clone(&flow_tasks);
    let stop_notify_lwip = Arc::clone(&stop_notify);

    let mut lwip_guard = AbortOnDrop::new(tokio::spawn(async move {
        let mut udp_flows: HashMap<FlowKey, UdpFlowEntry> = HashMap::new();
        let mut udp_tasks: JoinSet<FlowKey> = JoinSet::new();

        loop {
            tokio::select! {
                pkt = stack_ingress_rx.recv() => {
                    match pkt {
                        Some(frame) => {
                            if let Err(e) = stack.send(frame).await {
                                debug!("tun stack send error: {e}");
                                break;
                            }
                        }
                        None => break,
                    }
                }
                pkt = stack.next() => {
                    match pkt {
                        Some(Ok(frame)) => {
                            let _ = egress_tx_lwip.try_send(frame);
                        }
                        Some(Err(e)) => {
                            debug!("tun stack recv error: {e}");
                            break;
                        }
                        None => break,
                    }
                }
                accepted = tcp_listener.next() => {
                    match accepted {
                        Some((stream, local_addr, remote_addr)) => {
                            if is_loopback(remote_addr.ip()) {
                                drop(stream);
                                continue;
                            }
                            if dns_rule.matches(remote_addr.ip(), remote_addr.port()) {
                                let handle = tokio::spawn(handle_tcp_dns(stream));
                                track_flow_task(&flow_tasks_lwip, handle);
                                continue;
                            }
                            let local_origin = local_tun.is_local_origin(local_addr.ip());
                            let handle = tokio::spawn(dispatch_tcp(
                                stream,
                                local_addr,
                                remote_addr,
                                local_origin,
                            ));
                            track_flow_task(&flow_tasks_lwip, handle);
                        }
                        None => break,
                    }
                }
                udp_pkt = udp_read.next() => {
                    match udp_pkt {
                        Some((payload, src, dst)) => {
                            if is_loopback(dst.ip()) {
                                continue;
                            }
                            let key = (src, dst);
                            if let Some(entry) = udp_flows.get(&key) {
                                if !entry.tx.is_closed() {
                                    entry.last_activity.store(activity_ms(), Ordering::Relaxed);
                                    let _ = entry.tx.try_send(payload);
                                    continue;
                                }
                                udp_flows.remove(&key);
                            }

                            // Reclaim finished flow tasks and enforce MAX_UDP_FLOWS via LRU.
                            while let Some(res) = udp_tasks.try_join_next() {
                                if let Ok(done_key) = res {
                                    if udp_flows
                                        .get(&done_key)
                                        .is_some_and(|e| e.tx.is_closed())
                                    {
                                        udp_flows.remove(&done_key);
                                    }
                                }
                            }
                            if udp_flows.len() >= MAX_UDP_FLOWS {
                                udp_flows.retain(|_, e| !e.tx.is_closed());
                            }
                            if udp_flows.len() >= MAX_UDP_FLOWS {
                                if let Some(victim) = udp_flows
                                    .iter()
                                    .min_by_key(|(_, e)| e.last_activity.load(Ordering::Relaxed))
                                    .map(|(k, _)| *k)
                                {
                                    udp_flows.remove(&victim);
                                }
                            }

                            let (tx, rx) = mpsc::channel(UDP_FLOW_QUEUE);
                            let _ = tx.try_send(payload);
                            let last_activity = Arc::new(AtomicU64::new(activity_ms()));
                            let local_origin = local_tun.is_local_origin(src.ip());
                            udp_tasks.spawn(run_udp_flow(
                                src,
                                dst,
                                local_origin,
                                rx,
                                udp_reply_tx_lwip.clone(),
                                Arc::clone(&last_activity),
                            ));
                            udp_flows.insert(key, UdpFlowEntry { tx, last_activity });
                        }
                        None => break,
                    }
                }
                Some(res) = udp_tasks.join_next(), if !udp_tasks.is_empty() => {
                    if let Ok(done_key) = res {
                        if udp_flows.get(&done_key).is_some_and(|e| e.tx.is_closed()) {
                            udp_flows.remove(&done_key);
                        }
                    }
                }
                msg = udp_reply_rx.recv() => {
                    match msg {
                        Some((data, src, dst)) => {
                            if let Err(e) = udp_write.send_to(&data, &src, &dst) {
                                if e.kind() == io::ErrorKind::WouldBlock {
                                    // Drop only the single congested datagram; never tear down
                                    // the entire lwIP netstack during a UDP burst.
                                    continue;
                                }
                                debug!("tun UDP reply send error: {e}");
                                break;
                            }
                        }
                        None => break,
                    }
                }
            }
        }
        drop(udp_flows);
        udp_tasks.shutdown().await;
        // Wake the TUN reader immediately if the lwIP driver exited unexpectedly.
        stop_notify_lwip.notify_waiters();
    }));

    let stop_notify_writer = Arc::clone(&stop_notify);
    let stop_flag_writer = Arc::clone(&stop_flag);
    let fatal_write_err_writer = Arc::clone(&fatal_write_err);
    let tun_fd_writer = Arc::clone(&tun_fd);
    let mut tun_writer_guard = AbortOnDrop::new(tokio::spawn(async move {
        while let Some(pkt) = egress_rx.recv().await {
            if stop_flag_writer.load(Ordering::SeqCst) {
                return;
            }
            let write_fut = async {
                loop {
                    let mut guard = tun_fd_writer.writable().await?;
                    match guard.try_io(|_| {
                        let written = unsafe {
                            libc::write(fd, pkt.as_ptr() as *const c_void, pkt.len())
                        };
                        if written >= 0 {
                            Ok(())
                        } else {
                            let err = io::Error::last_os_error();
                            if err.raw_os_error() == Some(libc::ENOBUFS) {
                                Err(io::Error::from(io::ErrorKind::WouldBlock))
                            } else {
                                Err(err)
                            }
                        }
                    }) {
                        Ok(Ok(())) => return Ok(()),
                        Ok(Err(e)) if e.raw_os_error() == Some(libc::EINTR) => continue,
                        Ok(Err(e)) => return Err(e),
                        Err(_would_block) => continue,
                    }
                }
            };
            let wait_res = tokio::select! {
                biased;
                _ = stop_notify_writer.notified() => return,
                r = tokio::time::timeout(EGRESS_WRITE_WAIT, write_fut) => r,
            };
            match wait_res {
                Ok(Ok(())) => {}
                Ok(Err(err)) => {
                    // Fatal fd error (EBADF / ENODEV / EIO): system VPN interface was revoked.
                    warn!(
                        "tun: fatal write error errno={}; shutting down TUN",
                        err.raw_os_error().unwrap_or(0)
                    );
                    *fatal_write_err_writer.lock() = Some(err);
                    stop_notify_writer.notify_waiters();
                    return;
                }
                Err(_) => {
                    // Still congested after epoll writable wait: drop single packet.
                }
            }
        }
    }));

    let tun_fd_reader = Arc::clone(&tun_fd);
    let mut tun_reader_guard = AbortOnDrop::new(tokio::spawn(async move {
        let stopped = stop_notify.notified();
        tokio::pin!(stopped);
        if stop_flag.load(Ordering::SeqCst) {
            return Ok(());
        }
        let mut read_buf = vec![0u8; 65535];

        loop {
            let mut ready = tokio::select! {
                _ = &mut stopped => return Ok(()),
                ready = tun_fd_reader.readable() => match ready {
                    Ok(ready) => ready,
                    Err(e) => {
                        warn!("tun: poll readable error: {e}");
                        return Err(e);
                    }
                },
            };

            loop {
                let n = unsafe {
                    libc::read(fd, read_buf.as_mut_ptr() as *mut c_void, read_buf.len())
                };
                if n == 0 {
                    // EOF on TUN fd indicates the VPN interface was torn down by Android.
                    return Err(io::Error::new(
                        io::ErrorKind::BrokenPipe,
                        "TUN interface closed (EOF)",
                    ));
                }
                if n < 0 {
                    let err = io::Error::last_os_error();
                    let errno = err.raw_os_error().unwrap_or(0);
                    if errno == libc::EAGAIN || errno == libc::EWOULDBLOCK || errno == libc::EINTR {
                        ready.clear_ready();
                        break;
                    }
                    // Fatal fd error (EBADF / ENODEV / EIO) — stop immediately instead of spinning.
                    return Err(err);
                }
                let ip_data = &read_buf[..n as usize];

                if let Some(udp) = parse_udp_packet(ip_data) {
                    if is_loopback(udp.dst_ip) {
                        continue;
                    }
                    if dns_rule.matches(udp.dst_ip, udp.dst_port) {
                        let Ok(permit) = Arc::clone(&dns_sem).try_acquire_owned() else {
                            continue;
                        };
                        let request = ip_data.to_vec();
                        let egress = egress_tx.clone();
                        let handle = tokio::spawn(async move {
                            let _permit = permit;
                            let work = async {
                                let Some(parsed) = parse_udp_packet(&request) else {
                                    return;
                                };
                                let Some(resolver) = state::current_resolver() else {
                                    return;
                                };
                                let Ok(reply_payload) =
                                    DnsServer::handle_query(parsed.payload, &resolver).await
                                else {
                                    return;
                                };
                                if let Some(reply_pkt) = build_udp_reply(&request, &reply_payload) {
                                    let _ = egress.try_send(reply_pkt);
                                }
                            };
                            let _ = tokio::time::timeout(DNS_TASK_TIMEOUT, work).await;
                        });
                        track_flow_task(&flow_tasks_dns, handle);
                        continue;
                    }
                }

                let sent = tokio::select! {
                    biased;
                    () = &mut stopped => false,
                    res = stack_ingress_tx.send(ip_data.to_vec()) => res.is_ok(),
                };
                if !sent {
                    return Ok(());
                }
            }
        }
    }));

    let reader_res = match tun_reader_guard.take() {
        Some(handle) => handle.await.unwrap_or(Ok(())),
        None => Ok(()),
    };
    abort_flow_tasks(&flow_tasks).await;
    drop(udp_reply_tx);
    if let Some(mut lwip_handle) = lwip_guard.take() {
        if tokio::time::timeout(FLOW_ABORT_TIMEOUT, &mut lwip_handle)
            .await
            .is_err()
        {
            lwip_handle.abort();
            let _ = lwip_handle.await;
        }
    }
    abort_flow_tasks(&flow_tasks).await;
    if let Some(tun_writer_handle) = tun_writer_guard.take() {
        tun_writer_handle.abort();
        let _ = tun_writer_handle.await;
    }

    // Wait briefly for lwIP core teardown to finish cleanly before returning.
    let mut done_rx = done_rx;
    let _ = tokio::time::timeout(Duration::from_secs(2), done_rx.wait_for(|done| *done)).await;
    reader_res.and_then(|()| match fatal_write_err.lock().take() {
        Some(err) => Err(err),
        None => Ok(()),
    })
}

fn is_loopback(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => v4.is_loopback(),
        IpAddr::V6(v6) => v6.is_loopback() || v6.to_ipv4_mapped().is_some_and(|v4| v4.is_loopback()),
    }
}

fn track_flow_task(flow_tasks: &FlowTasks, handle: JoinHandle<()>) {
    let mut tasks = flow_tasks.lock();
    if tasks.len() >= 32 {
        tasks.retain(|t| !t.is_finished());
    }
    tasks.push(handle);
}

async fn abort_flow_tasks(flow_tasks: &FlowTasks) {
    let tasks: Vec<_> = flow_tasks.lock().drain(..).collect();
    for task in &tasks {
        task.abort();
    }
    let _ = tokio::time::timeout(FLOW_ABORT_TIMEOUT, async move {
        for task in tasks {
            let _ = task.await;
        }
    })
    .await;
}

/// RFC 1035 DNS-over-TCP hijack (2-byte big-endian length prefix per message).
async fn handle_tcp_dns(mut stream: lwip::TcpStream) {
    let mut len_buf = [0u8; 2];
    let mut query_buf = vec![0u8; 4096];
    loop {
        let read_len = tokio::time::timeout(TCP_DNS_IDLE_TIMEOUT, stream.read_exact(&mut len_buf)).await;
        if !matches!(read_len, Ok(Ok(_))) {
            return;
        }
        let msg_len = u16::from_be_bytes(len_buf) as usize;
        if msg_len == 0 || msg_len > query_buf.len() {
            return;
        }
        let read_body =
            tokio::time::timeout(TCP_DNS_IDLE_TIMEOUT, stream.read_exact(&mut query_buf[..msg_len]))
                .await;
        if !matches!(read_body, Ok(Ok(_))) {
            return;
        }
        let Some(resolver) = state::current_resolver() else {
            return;
        };
        let Ok(Ok(reply)) = tokio::time::timeout(
            DNS_TASK_TIMEOUT,
            DnsServer::handle_query(&query_buf[..msg_len], &resolver),
        )
        .await
        else {
            return;
        };
        let Ok(reply_len) = u16::try_from(reply.len()) else {
            return;
        };
        if stream.write_all(&reply_len.to_be_bytes()).await.is_err()
            || stream.write_all(&reply).await.is_err()
            || stream.flush().await.is_err()
        {
            return;
        }
    }
}

async fn dispatch_tcp(
    stream: lwip::TcpStream,
    src_addr: SocketAddr,
    dst_addr: SocketAddr,
    local_origin: bool,
) {
    let Some(tunnel) = state::current_tunnel() else {
        return;
    };

    let mut metadata = Metadata {
        network: Network::Tcp,
        conn_type: ConnType::Tun,
        src_ip: Some(src_addr.ip()),
        src_port: src_addr.port(),
        dst_ip: Some(dst_addr.ip()),
        dst_port: dst_addr.port(),
        local_origin,
        ..Default::default()
    };

    if let Some((uid, pkg)) = protect::lookup_owner(protect::IPPROTO_TCP, src_addr, dst_addr).await
    {
        metadata.uid = Some(uid);
        if let Some(pkg) = pkg {
            metadata.process = pkg.into();
        }
    }

    let proxy_conn: Box<dyn ProxyConn> = Box::new(NetstackConn(stream));
    let inner = Arc::clone(tunnel.inner());
    meow_tunnel::tcp::handle_tcp(&inner, proxy_conn, metadata).await;
}

struct NetstackConn(lwip::TcpStream);

impl AsyncRead for NetstackConn {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        Pin::new(&mut self.0).poll_read(cx, buf)
    }
}

impl AsyncWrite for NetstackConn {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut self.0).poll_write(cx, buf)
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.0).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.0).poll_shutdown(cx)
    }
}

impl ProxyConn for NetstackConn {}

/// Per-flow UDP actor keyed by `(src, original_dst)`.
/// Preserves FIFO datagram order, avoids per-packet task spawning and repeated
/// DNS/UID lookups, respects `hosts:` overrides and domain-capable proxies via
/// `resolve_proxy_lazy` + `dial_udp_with_literal_retry_routed`, and tears down
/// promptly on idle timeout, controller close, or `Tunnel::close_all_udp_sessions`.
async fn run_udp_flow(
    src: SocketAddr,
    dst: SocketAddr,
    local_origin: bool,
    mut rx: mpsc::Receiver<Vec<u8>>,
    reply_tx: mpsc::Sender<UdpMsg>,
    last_activity: Arc<AtomicU64>,
) -> FlowKey {
    let key = (src, dst);
    let Some(tunnel) = state::current_tunnel() else {
        return key;
    };
    let inner = tunnel.inner();
    let mut flush = inner.udp_flush_watch();
    if flush.is_flushed() {
        return key;
    }

    let mut metadata = Metadata {
        network: Network::Udp,
        conn_type: ConnType::Tun,
        src_ip: Some(src.ip()),
        src_port: src.port(),
        dst_ip: Some(dst.ip()),
        dst_port: dst.port(),
        local_origin,
        ..Default::default()
    };

    let owner = tokio::select! {
        biased;
        () = flush.flushed() => return key,
        o = protect::lookup_owner(protect::IPPROTO_UDP, src, dst) => o,
    };
    if let Some((uid, pkg)) = owner {
        metadata.uid = Some(uid);
        if let Some(pkg) = pkg {
            metadata.process = pkg.into();
        }
    }

    if matches!(
        inner.pre_handle_metadata(&mut metadata),
        meow_tunnel::PreHandleVerdict::Drop
    ) {
        return key;
    }

    let hosts_override = if metadata.domain_udp_target().is_some() {
        let resolver = inner.resolver();
        let ov = tokio::select! {
            biased;
            () = flush.flushed() => return key,
            res = resolver.resolve_hosts_override(&metadata.host) => res,
        };
        match ov {
            HostsOverride::None => false,
            HostsOverride::Resolved(ip) => {
                metadata.dst_ip = Some(ip);
                true
            }
            HostsOverride::NoEnabledAddress => return key,
        }
    } else {
        false
    };

    let target = tokio::select! {
        biased;
        () = flush.flushed() => return key,
        t = inner.resolve_proxy_lazy(&mut metadata) => t,
    };
    let Some(target) = target else {
        return key;
    };

    let proxy = &target.adapter;
    let dialed = tokio::select! {
        biased;
        () = flush.flushed() => return key,
        res = async {
            if hosts_override && metadata.dst_ip.is_some() {
                let mut lease = UdpSelectionLease::default();
                lease
                    .dial(async {
                        prime_udp_selection_shape(proxy.as_ref(), &metadata).await;
                        inner.dial_udp_hosts_override(&target, &mut metadata).await
                    })
                    .await
            } else {
                inner
                    .dial_udp_with_literal_retry_routed(
                        proxy.as_ref(),
                        &mut metadata,
                        &target.rule_name,
                        &target.rule_payload,
                    )
                    .await
            }
        } => res,
    };

    let Ok(conn) = dialed else {
        return key;
    };
    let dst_addr = if proxy.adapter_type() == AdapterType::Dns {
        metadata.dns_udp_dst(Some(dst))
    } else {
        SocketAddr::new(
            metadata.dst_ip.unwrap_or(IpAddr::V4(Ipv4Addr::UNSPECIFIED)),
            metadata.dst_port,
        )
    };
    // Release route-table snapshot before entering steady-state relay.
    drop(target);
    if flush.is_flushed() {
        let _ = conn.close();
        return key;
    }

    let conn: Arc<dyn ProxyPacketConn> = Arc::from(conn);
    let _close_guard = PacketConnCloseGuard(Arc::clone(&conn));

    let (up_tx, mut up_rx) = mpsc::channel::<Vec<u8>>(UDP_FLOW_QUEUE);
    let mut reply_task: JoinSet<()> = JoinSet::new();
    reply_task.spawn({
        let conn = Arc::clone(&conn);
        async move {
            let mut buf = vec![0u8; 65535];
            while let Ok((n, _from)) = conn.read_packet(&mut buf).await {
                if up_tx.send(buf[..n].to_vec()).await.is_err() {
                    break;
                }
            }
        }
    });

    let idle_dur = meow_tunnel::udp::DEFAULT_UDP_IDLE;
    let idle = tokio::time::sleep_until(tokio::time::Instant::now() + idle_dur);
    tokio::pin!(idle);
    let mut closed = conn.controller_closed();

    loop {
        tokio::select! {
            () = &mut closed => break,
            () = &mut idle => break,
            () = flush.flushed() => break,
            queued = rx.recv() => {
                let Some(payload) = queued else {
                    break;
                };
                let write_res = tokio::select! {
                    () = &mut closed => break,
                    () = &mut idle => break,
                    () = flush.flushed() => break,
                    r = conn.write_packet(&payload, &dst_addr) => r,
                };
                if write_res.is_err() {
                    break;
                }
                last_activity.store(activity_ms(), Ordering::Relaxed);
                idle.as_mut().reset(tokio::time::Instant::now() + idle_dur);
            }
            reply = up_rx.recv() => {
                // `up_tx` is owned exclusively by `reply_task`, so `None` cleanly
                // signals reader exit AFTER draining every buffered reply packet.
                let Some(data) = reply else {
                    break;
                };
                match reply_tx.try_send((data, dst, src)) {
                    Ok(()) => {
                        last_activity.store(activity_ms(), Ordering::Relaxed);
                        idle.as_mut().reset(tokio::time::Instant::now() + idle_dur);
                    }
                    Err(mpsc::error::TrySendError::Full(_)) => continue,
                    Err(mpsc::error::TrySendError::Closed(_)) => break,
                }
            }
        }
    }

    let _ = conn.close();
    reply_task.shutdown().await;
    key
}

// ---------------------------------------------------------------------------
// IPv4 / IPv6 UDP packet parsing and reply synthesis for in-process DNS
// ---------------------------------------------------------------------------

struct ParsedUdp<'a> {
    dst_ip: IpAddr,
    dst_port: u16,
    payload: &'a [u8],
}

fn parse_udp_packet(ip_data: &[u8]) -> Option<ParsedUdp<'_>> {
    if ip_data.is_empty() {
        return None;
    }
    match ip_data[0] >> 4 {
        4 => {
            if ip_data.len() < 28 || ip_data[9] != 17 {
                return None;
            }
            let ihl = (ip_data[0] & 0x0F) as usize * 4;
            if ihl < 20 || ip_data.len() < ihl + 8 {
                return None;
            }
            let dst_ip = IpAddr::V4(Ipv4Addr::new(
                ip_data[16],
                ip_data[17],
                ip_data[18],
                ip_data[19],
            ));
            let dst_port = u16::from_be_bytes([ip_data[ihl + 2], ip_data[ihl + 3]]);
            let udp_len = u16::from_be_bytes([ip_data[ihl + 4], ip_data[ihl + 5]]) as usize;
            let start = ihl + 8;
            let end = (ihl + udp_len).min(ip_data.len());
            if start > end {
                return None;
            }
            Some(ParsedUdp {
                dst_ip,
                dst_port,
                payload: &ip_data[start..end],
            })
        }
        6 => {
            if ip_data.len() < 48 || ip_data[6] != 17 {
                return None;
            }
            let mut dst_octets = [0u8; 16];
            dst_octets.copy_from_slice(&ip_data[24..40]);
            let dst_ip = IpAddr::V6(Ipv6Addr::from(dst_octets));
            let dst_port = u16::from_be_bytes([ip_data[42], ip_data[43]]);
            let udp_len = u16::from_be_bytes([ip_data[44], ip_data[45]]) as usize;
            let start = 48;
            let end = (40 + udp_len).min(ip_data.len());
            if start > end {
                return None;
            }
            Some(ParsedUdp {
                dst_ip,
                dst_port,
                payload: &ip_data[start..end],
            })
        }
        _ => None,
    }
}

fn build_udp_reply(orig: &[u8], reply_payload: &[u8]) -> Option<Vec<u8>> {
    if orig.is_empty() {
        return None;
    }
    match orig[0] >> 4 {
        4 => build_ipv4_udp_reply(orig, reply_payload),
        6 => build_ipv6_udp_reply(orig, reply_payload),
        _ => None,
    }
}

fn build_ipv4_udp_reply(orig: &[u8], reply_payload: &[u8]) -> Option<Vec<u8>> {
    if orig.len() < 28 || orig[9] != 17 {
        return None;
    }
    let ihl = (orig[0] & 0x0F) as usize * 4;
    if ihl < 20 || orig.len() < ihl + 8 {
        return None;
    }
    let payload_len = u16::try_from(reply_payload.len()).ok()?;
    let udp_len = 8u16.checked_add(payload_len)?;
    let total_len = 20u16.checked_add(udp_len)?;

    let mut pkt = Vec::with_capacity(usize::from(total_len));
    pkt.push(0x45);
    pkt.push(0x00);
    pkt.extend_from_slice(&total_len.to_be_bytes());
    pkt.extend_from_slice(&[0, 0]);
    pkt.extend_from_slice(&[0x40, 0x00]);
    pkt.push(64);
    pkt.push(17);
    pkt.extend_from_slice(&[0, 0]);
    pkt.extend_from_slice(&orig[16..20]); // src = orig dst
    pkt.extend_from_slice(&orig[12..16]); // dst = orig src

    let ip_cksum = internet_checksum(&pkt[0..20]);
    pkt[10..12].copy_from_slice(&ip_cksum.to_be_bytes());

    pkt.extend_from_slice(&orig[ihl + 2..ihl + 4]); // src port = orig dst port
    pkt.extend_from_slice(&orig[ihl..ihl + 2]); // dst port = orig src port
    pkt.extend_from_slice(&udp_len.to_be_bytes());
    pkt.extend_from_slice(&[0, 0]);
    pkt.extend_from_slice(reply_payload);
    Some(pkt)
}

fn build_ipv6_udp_reply(orig: &[u8], reply_payload: &[u8]) -> Option<Vec<u8>> {
    if orig.len() < 48 || orig[6] != 17 {
        return None;
    }
    let payload_len = u16::try_from(reply_payload.len()).ok()?;
    let udp_len = 8u16.checked_add(payload_len)?;

    let mut pkt = Vec::with_capacity(40 + usize::from(udp_len));
    pkt.extend_from_slice(&[0x60, 0x00, 0x00, 0x00]);
    pkt.extend_from_slice(&udp_len.to_be_bytes());
    pkt.push(17); // Next Header = UDP
    pkt.push(64); // Hop Limit
    pkt.extend_from_slice(&orig[24..40]); // src = orig dst
    pkt.extend_from_slice(&orig[8..24]); // dst = orig src
    pkt.extend_from_slice(&orig[42..44]); // src port = orig dst port
    pkt.extend_from_slice(&orig[40..42]); // dst port = orig src port
    pkt.extend_from_slice(&udp_len.to_be_bytes());
    pkt.extend_from_slice(&[0, 0]); // checksum placeholder
    pkt.extend_from_slice(reply_payload);

    // IPv6 requires a non-zero UDP checksum (RFC 2460 §8.1).
    let mut pseudo = Vec::with_capacity(40 + usize::from(udp_len));
    pseudo.extend_from_slice(&pkt[8..40]); // src + dst
    pseudo.extend_from_slice(&u32::from(udp_len).to_be_bytes());
    pseudo.extend_from_slice(&[0, 0, 0, 17]);
    pseudo.extend_from_slice(&pkt[40..]);
    let mut cksum = internet_checksum(&pseudo);
    if cksum == 0 {
        cksum = 0xFFFF;
    }
    pkt[46..48].copy_from_slice(&cksum.to_be_bytes());
    Some(pkt)
}

fn internet_checksum(data: &[u8]) -> u16 {
    let mut sum: u32 = 0;
    let mut i = 0;
    while i + 1 < data.len() {
        sum += u32::from(u16::from_be_bytes([data[i], data[i + 1]]));
        i += 2;
    }
    if i < data.len() {
        sum += u32::from(data[i]) << 8;
    }
    while (sum >> 16) != 0 {
        sum = (sum & 0xFFFF) + (sum >> 16);
    }
    !(sum as u16)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn local_tun_addrs_matches_gateway_and_canonical_ipv6() {
        let single = LocalTunAddrs::parse("172.19.0.1/30");
        assert!(single.is_local_origin("172.19.0.1".parse().unwrap()));
        assert!(single.is_local_origin("::ffff:172.19.0.1".parse().unwrap()));
        assert!(!single.is_local_origin("172.19.0.2".parse().unwrap()));
        assert!(!single.is_local_origin("192.168.43.10".parse().unwrap()));

        let dual = LocalTunAddrs::parse("172.19.0.1/30, fdfe:dcba:9876::1/126");
        assert!(dual.is_local_origin("172.19.0.1".parse().unwrap()));
        assert!(dual.is_local_origin("fdfe:dcba:9876::1".parse().unwrap()));
        assert!(!dual.is_local_origin("fdfe:dcba:9876::2".parse().unwrap()));

        let empty = LocalTunAddrs::parse("");
        assert!(empty.is_local_origin("172.19.0.1".parse().unwrap()));
    }

    #[test]
    fn dns_hijack_rule_matches_any_or_portal() {
        let all = DnsHijackRule::parse("0.0.0.0");
        assert!(all.matches("8.8.8.8".parse().unwrap(), 53));
        assert!(!all.matches("8.8.8.8".parse().unwrap(), 443));

        let portal = DnsHijackRule::parse("172.19.0.2");
        assert!(portal.matches("172.19.0.2".parse().unwrap(), 53));
        assert!(!portal.matches("8.8.8.8".parse().unwrap(), 53));
    }

    #[test]
    fn ipv4_udp_parse_and_reply_roundtrip() {
        // Minimal IPv4 UDP packet: 172.19.0.1:53000 -> 172.19.0.2:53, payload "hi"
        let mut req = vec![
            0x45, 0x00, 0x00, 30, 0, 0, 0x40, 0, 64, 17, 0, 0, 172, 19, 0, 1, 172, 19, 0, 2,
            0xCF, 0x08, 0x00, 53, 0, 10, 0, 0, b'h', b'i',
        ];
        let cksum = internet_checksum(&req[..20]);
        req[10..12].copy_from_slice(&cksum.to_be_bytes());

        let parsed = parse_udp_packet(&req).unwrap();
        assert_eq!(parsed.dst_ip, IpAddr::V4(Ipv4Addr::new(172, 19, 0, 2)));
        assert_eq!(parsed.dst_port, 53);
        assert_eq!(parsed.payload, b"hi");

        let reply = build_udp_reply(&req, b"pong").unwrap();
        let parsed_reply = parse_udp_packet(&reply).unwrap();
        assert_eq!(parsed_reply.dst_ip, IpAddr::V4(Ipv4Addr::new(172, 19, 0, 1)));
        assert_eq!(parsed_reply.dst_port, 0xCF08);
        assert_eq!(parsed_reply.payload, b"pong");
        assert_eq!(internet_checksum(&reply[..20]), 0);
    }

    #[tokio::test]
    async fn abort_on_drop_cancels_child_task_immediately() {
        let (drop_tx, drop_rx) = tokio::sync::oneshot::channel::<()>();
        struct NotifyOnDrop(Option<tokio::sync::oneshot::Sender<()>>);
        impl Drop for NotifyOnDrop {
            fn drop(&mut self) {
                if let Some(tx) = self.0.take() {
                    let _ = tx.send(());
                }
            }
        }

        let guard = AbortOnDrop::new(tokio::spawn(async move {
            let _sentinel = NotifyOnDrop(Some(drop_tx));
            std::future::pending::<()>().await;
        }));
        tokio::task::yield_now().await;
        drop(guard);

        tokio::time::timeout(Duration::from_secs(1), drop_rx)
            .await
            .expect("child task must be aborted promptly when AbortOnDrop drops")
            .expect("sentinel drop signal must fire");
    }
}
