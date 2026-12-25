//! HTTP kliens (mureq 3 + rustls ring provider + webpki gyökerek) és streamelt
//! letöltés SHA-1 ellenőrzéssel, újrapróbálkozással és megszakítás-támogatással.

use crate::error::{Error, Result};
use crate::event::Reporter;
use sha1::{Digest, Sha1};
use std::fs::{self, File};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;

pub const USER_AGENT: &str = "mvp-launcher-mobile/0.1.0 (me.gabix.mvplauncher)";
const COPY_BUF: usize = 64 * 1024;

/// A launcher által használt HTTP kliens. A rustls ring providert
/// explicit megadjuk, mert nincs folyamat-szintű alapértelmezett provider.
#[allow(deprecated)] // a ring provider az egyetlen, ami Androidon cmake nelkul is mukodik; a figyelmeztetes a post-quantum algoritmusokra vonatkozik
pub fn agent() -> Result<ureq::Agent> {
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let tls = ureq::tls::TlsConfig::builder()
        .provider(ureq::tls::TlsProvider::Rustls)
        .root_certs(ureq::tls::RootCerts::WebPki)
        .unversioned_rustls_crypto_provider(provider)
        .build();
    let config = ureq::config::Config::builder()
        .tls_config(tls)
        .user_agent(USER_AGENT)
        .timeout_connect(Some(Duration::from_secs(30)))
        .timeout_recv_response(Some(Duration::from_secs(60)))
        .http_status_as_error(false)
        .build();
    Ok(ureq::Agent::new_with_config(config))
}

fn check_status(url: &str, resp: &ureq::http::Response<ureq::Body>) -> Result<()> {
    let status = resp.status().as_u16();
    if !(200..300).contains(&status) {
        return Err(Error::http(format!("{url}: HTTP {status}")));
    }
    Ok(())
}

/// GET → JSON érték.
pub fn get_json(agent: &ureq::Agent, url: &str) -> Result<serde_json::Value> {
    let mut resp = agent
        .get(url)
        .call()
        .map_err(|e| Error::http(format!("{url}: {e}")))?;
    check_status(url, &resp)?;
    let bytes = resp
        .body_mut()
        .read_to_vec()
        .map_err(|e| Error::http(format!("{url}: {e}")))?;
    Ok(serde_json::from_slice(&bytes)?)
}

/// GET → nyers bájtok (kis válaszokhoz).
pub fn get_bytes(agent: &ureq::Agent, url: &str) -> Result<Vec<u8>> {
    let mut resp = agent
        .get(url)
        .call()
        .map_err(|e| Error::http(format!("{url}: {e}")))?;
    check_status(url, &resp)?;
    resp.body_mut()
        .read_to_vec()
        .map_err(|e| Error::http(format!("{url}: {e}")))
}

pub fn sha1_file(path: &Path) -> Result<String> {
    let mut file = File::open(path)?;
    let mut hasher = Sha1::new();
    let mut buf = vec![0u8; COPY_BUF];
    loop {
        let n = file.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hex::encode(hasher.finalize()))
}

/// Igaz, ha a fájl létezik és az elvárt méretű (ha van elvárt méret).
/// Ha nincs elvárt méret, de van elvárt SHA-1, a hash-t ellenőrzi.
pub fn is_valid_file(path: &Path, size: Option<u64>, sha1: Option<&str>) -> bool {
    let Ok(meta) = fs::metadata(path) else {
        return false;
    };
    if !meta.is_file() {
        return false;
    }
    if let Some(size) = size {
        if size > 0 && meta.len() != size {
            return false;
        }
        // Ha a méret stimmel, a hash ellenőrzésétől eltekintünk (a nagy
        // asset-készletnél ez minden indításnál több száz MB olvasás lenne).
        return true;
    }
    match sha1 {
        Some(expected) => sha1_file(path)
            .map(|actual| actual.eq_ignore_ascii_case(expected))
            .unwrap_or(false),
        None => true,
    }
}

#[derive(Debug, Clone, Copy)]
pub struct DownloadSpec<'a> {
    pub url: &'a str,
    pub dest: &'a Path,
    /// Elvárt SHA-1 (kisbetűs hex); ha jelen van, letöltés után ellenőrizzük.
    pub sha1: Option<&'a str>,
    /// Elvárt méret bájtban; ha jelen van, a meglévő fájlt méret alapján
    /// tekintjük érvényesnek.
    pub size: Option<u64>,
}

/// Bájtok SHA-1 lenyomata kisbetűs hexként.
pub fn sha1_bytes(bytes: &[u8]) -> String {
    let mut hasher = Sha1::new();
    hasher.update(bytes);
    hex::encode(hasher.finalize())
}

/// Letölt egy fájlt a `dest` útvonalra, ha az még nincs érvényesen a helyén.
/// A letöltés `.part` fájlba történik, így megszakítás esetén nem marad
/// félkész fájl a végleges helyen. Hálózati hibánál legfeljebb háromszor
/// próbálkozik.
pub fn download(
    agent: &ureq::Agent,
    spec: DownloadSpec<'_>,
    reporter: &mut Reporter<'_>,
) -> Result<()> {
    if is_valid_file(spec.dest, spec.size, spec.sha1) {
        return Ok(());
    }
    if let Some(parent) = spec.dest.parent() {
        fs::create_dir_all(parent)?;
    }

    let mut last_error: Option<Error> = None;
    for attempt in 1..=3 {
        reporter.check()?;
        let mut messages: Vec<String> = Vec::new();
        let result = {
            let cancel = reporter.cancel_flag();
            download_with_cancel(agent, spec, cancel, |m| messages.push(m.to_string()))
        };
        for m in messages {
            reporter.log(m);
        }
        match result {
            Ok(()) => return Ok(()),
            Err(Error::Cancelled) => return Err(Error::Cancelled),
            Err(e) => {
                reporter.log(format!(
                    "Letöltési hiba ({} próba): {} ({e})",
                    attempt,
                    spec.url
                ));
                last_error = Some(e);
            }
        }
    }
    Err(last_error.unwrap_or_else(|| Error::http(format!("{}: sikertelen letöltés", spec.url))))
}

/// Letöltés `Reporter` nélkül, megosztható megszakítás-jelzővel (párhuzamos
/// asset-letöltéshez). Hálózati hibánál háromszor próbálkozik, a naplóüzeneteket
/// az `on_log` kapja.
pub fn download_with_cancel(
    agent: &ureq::Agent,
    spec: DownloadSpec<'_>,
    cancel: Option<&AtomicBool>,
    mut on_log: impl FnMut(&str),
) -> Result<()> {
    if is_valid_file(spec.dest, spec.size, spec.sha1) {
        return Ok(());
    }
    if let Some(parent) = spec.dest.parent() {
        fs::create_dir_all(parent)?;
    }
    let mut last_error: Option<Error> = None;
    for attempt in 1..=3 {
        if cancel.map(|c| c.load(Ordering::Relaxed)).unwrap_or(false) {
            return Err(Error::Cancelled);
        }
        match download_once(agent, spec, cancel) {
            Ok(()) => return Ok(()),
            Err(Error::Cancelled) => return Err(Error::Cancelled),
            Err(e) => {
                on_log(&format!(
                    "Letöltési hiba ({} próba): {} ({e})",
                    attempt, spec.url
                ));
                last_error = Some(e);
                if attempt < 3 {
                    // Rövid szünet: mobilon a hálózatváltás (Wi-Fi → mobilnet, VPN)
                    // miatti pár száz ms-os kiesés ne szakítsa meg a letöltést.
                    std::thread::sleep(Duration::from_millis(400 * attempt as u64));
                }
            }
        }
    }
    Err(last_error.unwrap_or_else(|| Error::http(format!("{}: sikertelen letöltés", spec.url))))
}

fn part_path(dest: &Path) -> PathBuf {
    let mut name = dest
        .file_name()
        .map(|n| n.to_os_string())
        .unwrap_or_default();
    name.push(".part");
    dest.with_file_name(name)
}

fn download_once(
    agent: &ureq::Agent,
    spec: DownloadSpec<'_>,
    cancel: Option<&AtomicBool>,
) -> Result<()> {
    let part = part_path(spec.dest);

    let result = (|| -> Result<()> {
        let mut resp = agent
            .get(spec.url)
            .call()
            .map_err(|e| Error::http(format!("{}: {e}", spec.url)))?;
        check_status(spec.url, &resp)?;
        let mut reader = resp.body_mut().as_reader();
        let mut writer = std::io::BufWriter::new(File::create(&part)?);
        let mut hasher = Sha1::new();
        let mut buf = vec![0u8; COPY_BUF];
        loop {
            if cancel.map(|c| c.load(Ordering::Relaxed)).unwrap_or(false) {
                return Err(Error::Cancelled);
            }
            let n = reader
                .read(&mut buf)
                .map_err(|e| Error::http(format!("{}: {e}", spec.url)))?;
            if n == 0 {
                break;
            }
            hasher.update(&buf[..n]);
            writer.write_all(&buf[..n])?;
        }
        writer.flush()?;
        drop(writer);

        if let Some(expected) = spec.sha1 {
            let actual = hex::encode(hasher.finalize());
            if !actual.eq_ignore_ascii_case(expected) {
                return Err(Error::http(format!(
                    "{}: SHA-1 eltérés (várt {expected}, kapott {actual})",
                    spec.url
                )));
            }
        } else if let Some(size) = spec.size {
            let actual = fs::metadata(&part).map(|m| m.len()).unwrap_or(0);
            if size > 0 && actual != size {
                return Err(Error::http(format!(
                    "{}: méret eltérés (várt {size}, kapott {actual})",
                    spec.url
                )));
            }
        }
        Ok(())
    })();

    match result {
        Ok(()) => {
            if spec.dest.exists() {
                let _ = fs::remove_file(spec.dest);
            }
            fs::rename(&part, spec.dest)?;
            Ok(())
        }
        Err(e) => {
            let _ = fs::remove_file(&part);
            Err(e)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_files_by_size_and_hash() {
        let dir = tempfile::tempdir().unwrap();
        let f = dir.path().join("a.bin");
        fs::write(&f, b"hello").unwrap();
        assert!(is_valid_file(&f, Some(5), None));
        assert!(!is_valid_file(&f, Some(6), None));
        // "hello" SHA-1 = aaf4c61ddcc5e8a2dabede0f3b482cd9aea9434d
        assert!(is_valid_file(
            &f,
            None,
            Some("aaf4c61ddcc5e8a2dabede0f3b482cd9aea9434d")
        ));
        assert!(!is_valid_file(&f, None, Some("0000000000000000000000000000000000000000")));
        assert!(!is_valid_file(&dir.path().join("nincs"), Some(1), None));
    }

    #[test]
    fn sha1_matches_known_vector() {
        let dir = tempfile::tempdir().unwrap();
        let f = dir.path().join("a.bin");
        fs::write(&f, b"hello").unwrap();
        assert_eq!(
            sha1_file(&f).unwrap(),
            "aaf4c61ddcc5e8a2dabede0f3b482cd9aea9434d"
        );
    }
}
