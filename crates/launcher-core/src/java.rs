//! JRE 17 kezelés: a PojavLauncher által publikált Android OpenJDK
//! archívumok letöltése és kicsomagolása (`xz` + `tar`) a `runtime/jre17` alá.

use crate::error::{Error, Result};
use crate::event::Reporter;
use crate::net::{self, DownloadSpec};
use crate::paths::Paths;
use std::fs::{self, File};
use std::io::{BufReader, BufWriter, Write};
use std::path::Path;

pub const JRE_VERSION: &str = "jre17-ec28559";
const RELEASE_BASE: &str =
    "https://github.com/PojavLauncherTeam/android-openjdk-build-multiarch/releases/download/jre17-ec28559";

/// A támogatott Android ABI-k és a hozzájuk tartozó JRE archívumok.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Abi {
    Arm64,
    Arm,
    X86_64,
    X86,
}

impl Abi {
    /// `arm64-v8a` / `aarch64`, `armeabi-v7a` / `arm`, `x86_64`, `x86`.
    pub fn parse(value: &str) -> Option<Abi> {
        match value.trim().to_ascii_lowercase().as_str() {
            "arm64-v8a" | "aarch64" | "arm64" => Some(Abi::Arm64),
            "armeabi-v7a" | "armeabi" | "arm" => Some(Abi::Arm),
            "x86_64" | "amd64" => Some(Abi::X86_64),
            "x86" | "i686" | "i386" => Some(Abi::X86),
            _ => None,
        }
    }

    pub fn id(self) -> &'static str {
        match self {
            Abi::Arm64 => "arm64-v8a",
            Abi::Arm => "armeabi-v7a",
            Abi::X86_64 => "x86_64",
            Abi::X86 => "x86",
        }
    }

    /// Igaz, ha az ABI 32 bites (a JVM címtartománya korlátozott).
    pub fn is_32_bit(self) -> bool {
        matches!(self, Abi::Arm | Abi::X86)
    }

    /// A Mojang szabályokhoz használt `os.arch` érték.
    pub fn os_arch(self) -> &'static str {
        match self {
            Abi::Arm64 => "arm64",
            Abi::Arm => "arm",
            Abi::X86_64 => "x86_64",
            Abi::X86 => "x86",
        }
    }

    /// (archívum fájlnév, méret bájtban) a Pojav kiadásból.
    pub fn jre_archive(self) -> (&'static str, u64) {
        match self {
            Abi::Arm64 => ("jre17-arm64-20210825-release.tar.xz", 38_065_004),
            Abi::Arm => ("jre17-arm-20210914-release.tar.xz", 37_378_360),
            Abi::X86_64 => ("jre17-x86_64-20210825-release.tar.xz", 39_230_848),
            Abi::X86 => ("jre17-x86-20220225-release.tar.xz", 37_930_912),
        }
    }

    pub fn jre_url(self) -> String {
        let (name, _) = self.jre_archive();
        format!("{RELEASE_BASE}/{name}")
    }
}

/// Telepítve van-e a JRE (a marker fájl és a `libjvm.so` létezik).
pub fn is_installed(paths: &Paths) -> bool {
    if !paths.jvm_library().is_file() || !paths.jli_library().is_file() {
        return false;
    }
    match fs::read_to_string(paths.jre_marker()) {
        Ok(v) => v.trim() == JRE_VERSION,
        Err(_) => false,
    }
}

/// `runtime/jre17` eltávolítása, hogy egy sérült telepítés újraindítható legyen.
pub fn remove(paths: &Paths) -> Result<()> {
    let dir = paths.jre_dir();
    if dir.exists() {
        fs::remove_dir_all(&dir)?;
    }
    Ok(())
}

/// A JRE letöltése és kicsomagolása, ha még nincs telepítve.
/// Visszatér `true`-val, ha ténylegesen telepített, `false`-szal, ha már megvolt.
pub fn ensure_installed(
    agent: &ureq::Agent,
    paths: &Paths,
    abi: Abi,
    reporter: &mut Reporter<'_>,
) -> Result<bool> {
    if is_installed(paths) {
        reporter.log(format!("JRE 17 már telepítve: {}", paths.jre_dir().display()));
        return Ok(false);
    }

    let (archive_name, archive_size) = abi.jre_archive();
    let archive_path = paths.runtime_root().join(archive_name);
    fs::create_dir_all(paths.runtime_root())?;

    reporter.log(format!(
        "JRE 17 letöltése ({}, {} MB)…",
        abi.id(),
        archive_size / 1_048_576
    ));
    net::download(
        agent,
        DownloadSpec {
            url: &abi.jre_url(),
            dest: &archive_path,
            sha1: None,
            size: Some(archive_size),
        },
        reporter,
    )?;

    // Sérült korábbi kísérlet maradványainak eltakarítása.
    if paths.jre_dir().exists() {
        let _ = fs::remove_dir_all(paths.jre_dir());
    }
    fs::create_dir_all(paths.jre_dir())?;

    reporter.check()?;
    reporter.log("JRE 17 kicsomagolása…".to_string());
    extract_xz_tar(&archive_path, &paths.jre_dir())?;

    if !paths.jvm_library().is_file() || !paths.jli_library().is_file() {
        return Err(Error::Archive(format!(
            "a JRE kicsomagolása után hiányzik a libjvm.so vagy a libjli.so ({})",
            paths.jre_dir().display()
        )));
    }
    fs::write(paths.jre_marker(), JRE_VERSION)?;
    let _ = fs::remove_file(&archive_path);
    reporter.log(format!("JRE 17 telepítve: {}", paths.jre_dir().display()));
    Ok(true)
}

/// `.tar.xz` kicsomagolása: előbb xz → ideiglenes `.tar`, majd tar → `dest`.
/// A két lépés azért kell, mert a `tar` crate olvasót vár, az `lzma-rs`
/// pedig íróba dekompresszál.
pub fn extract_xz_tar(archive: &Path, dest: &Path) -> Result<()> {
    fs::create_dir_all(dest)?;
    let tar_path = archive.with_extension("tar.tmp");
    {
        let input = File::open(archive)?;
        let mut reader = BufReader::new(input);
        let output = File::create(&tar_path)?;
        let mut writer = BufWriter::new(output);
        lzma_rs::xz_decompress(&mut reader, &mut writer)
            .map_err(|e| Error::Archive(format!("xz dekompresszió: {e:?}")))?;
        writer.flush()?;
    }

    let unpack_result = (|| -> Result<()> {
        let tar_file = File::open(&tar_path)?;
        let mut tar = tar::Archive::new(BufReader::new(tar_file));
        tar.unpack(dest)
            .map_err(|e| Error::Archive(format!("tar kicsomagolás: {e}")))?;
        Ok(())
    })();

    let _ = fs::remove_file(&tar_path);
    unpack_result
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_abis() {
        assert_eq!(Abi::parse("arm64-v8a"), Some(Abi::Arm64));
        assert_eq!(Abi::parse("aarch64"), Some(Abi::Arm64));
        assert_eq!(Abi::parse("armeabi-v7a"), Some(Abi::Arm));
        assert_eq!(Abi::parse("x86_64"), Some(Abi::X86_64));
        assert_eq!(Abi::parse("x86"), Some(Abi::X86));
        assert_eq!(Abi::parse("riscv64"), None);
        assert_eq!(Abi::Arm.os_arch(), "arm");
        assert_eq!(Abi::Arm64.id(), "arm64-v8a");
        assert!(Abi::X86_64.jre_url().ends_with("jre17-x86_64-20210825-release.tar.xz"));
    }

    #[test]
    fn xz_tar_roundtrip() {
        // Egy apró .tar.xz előállítása az xz crate nélkül nem triviális, ezért
        // a kicsomagolást csak hibás bemenetre teszteljük itt; a valódi
        // archívummal a host teszt (tools) ellenőrzi.
        let dir = tempfile::tempdir().unwrap();
        let bad = dir.path().join("bad.tar.xz");
        fs::write(&bad, b"ez nem xz").unwrap();
        let dest = dir.path().join("out");
        let err = extract_xz_tar(&bad, &dest).unwrap_err();
        assert!(matches!(err, Error::Archive(_)));
        // Az ideiglenes .tar nem maradhat vissza.
        assert!(!dir.path().join("bad.tar.tmp").exists());
    }

    #[test]
    fn installed_check_requires_marker_and_libs() {
        let dir = tempfile::tempdir().unwrap();
        let paths = Paths::new(dir.path());
        assert!(!is_installed(&paths));
        fs::create_dir_all(paths.jre_dir().join("lib/server")).unwrap();
        fs::write(paths.jvm_library(), b"x").unwrap();
        fs::write(paths.jli_library(), b"x").unwrap();
        assert!(!is_installed(&paths)); // marker nélkül
        fs::write(paths.jre_marker(), JRE_VERSION).unwrap();
        assert!(is_installed(&paths));
        fs::write(paths.jre_marker(), "régi").unwrap();
        assert!(!is_installed(&paths));
    }
}
