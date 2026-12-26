fn main() {
    // XKB is loaded at runtime by winit. Its X11 module needs the other two
    // libraries too, so the search path must cover indirect dependencies.
    // Scope this to the workbench. Never change LD_LIBRARY_PATH for child tools.
    println!("cargo::rerun-if-changed=build.rs");
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("linux") {
        println!(
            "cargo::rustc-link-arg-bin=cordiact-gui=-Wl,--disable-new-dtags,-rpath,$ORIGIN/../lib/cordiact/x11"
        );
    }
}
