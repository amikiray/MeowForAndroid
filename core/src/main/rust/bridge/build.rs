use std::env;

fn main() {
    println!("cargo:rerun-if-env-changed=CARGO_CFG_TARGET_OS");
    println!("cargo:rerun-if-env-changed=BORING_BSSL_RUST_CPPLIB");

    if env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android") {
        // boring-sys links libc++ statically via BORING_BSSL_RUST_CPPLIB=c++_static
        // so the APK doesn't need libc++_shared.so; libc++_static requires c++abi.
        println!("cargo:rustc-link-lib=c++abi");
        println!("cargo:rustc-link-lib=log");
    }
}
