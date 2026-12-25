//! JRE archívum kicsomagolásának próbája:
//! `cargo run -p launcher-core --example jre_probe -- <archiv.tar.xz>`

use launcher_core::java;
use std::path::PathBuf;

fn main() {
    let archive = std::env::args()
        .nth(1)
        .map(PathBuf::from)
        .expect("használat: jre_probe <archiv.tar.xz>");
    let dest = std::env::temp_dir().join(format!("mvp-jre-probe-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&dest);
    let started = std::time::Instant::now();
    match java::extract_xz_tar(&archive, &dest) {
        Ok(()) => {
            let jvm = dest.join("lib").join("server").join("libjvm.so");
            let jli = dest.join("lib").join("libjli.so");
            let release = dest.join("release");
            println!(
                "kicsomagolva {} alá {} ms alatt",
                dest.display(),
                started.elapsed().as_millis()
            );
            println!(
                "libjvm.so: {} ({} B), libjli.so: {}, release: {}",
                jvm.is_file(),
                std::fs::metadata(&jvm).map(|m| m.len()).unwrap_or(0),
                jli.is_file(),
                release.is_file()
            );
            let java_bin = dest.join("bin").join("java");
            println!("bin/java: {}", java_bin.is_file());
            let _ = std::fs::remove_dir_all(&dest);
        }
        Err(e) => {
            eprintln!("hiba: {e}");
            let _ = std::fs::remove_dir_all(&dest);
            std::process::exit(1);
        }
    }
}
