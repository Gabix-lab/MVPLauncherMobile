//! Teljes telepítés: Mojang manifest → kliens jar → könyvtárak → assetek
//! (párhuzamos letöltés) → Fabric loader → JRE 17 → instance könyvtárak.
//! A haladás `Event::Stage { name: "install", done: 0..=1000, total: 1000 }`
//! eseményekként megy ki, így a felület egyetlen folyamatjelzőt mutathat.

use crate::error::{Error, Result};
use crate::event::Reporter;
use crate::fabric;
use crate::java::{self, Abi};
use crate::mods;
use crate::net::{self, DownloadSpec};
use crate::paths::{normalize_version, Paths};
use crate::version::{self, AssetIndex, Env};
use serde::Serialize;
use std::collections::HashSet;
use std::fs;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::Mutex;

const ASSET_BASE: &str = "https://resources.download.minecraft.net";
const TOTAL: u64 = 1000;
// A legtöbb asset apró fájl, ezért a sebességet a kérésenkénti késleltetés
// korlátozza; több párhuzamos kapcsolattal ez jobban kihasználható.
const ASSET_WORKERS: usize = 12;

// A teljes folyamat sávjai (ezrelékben).
const S_MANIFEST: (u64, u64) = (0, 10);
const S_CLIENT: (u64, u64) = (10, 50);
const S_LIBS: (u64, u64) = (60, 150);
const S_ASSETS: (u64, u64) = (210, 560);
const S_FABRIC: (u64, u64) = (770, 60);
const S_RUNTIME: (u64, u64) = (830, 150);
const S_FINAL: (u64, u64) = (980, 20);

fn emit(rep: &mut Reporter<'_>, span: (u64, u64), frac: f64, detail: impl Into<String>) {
    let done = span.0 + (span.1 as f64 * frac.clamp(0.0, 1.0)).round() as u64;
    rep.stage("install", done, TOTAL, detail);
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct InstallSummary {
    pub version: String,
    pub fabric_id: String,
    pub fabric_loader: String,
    /// Letöltendő (nem natív) könyvtárak száma.
    pub libraries: usize,
    /// Az asset indexben szereplő fájlok száma.
    pub assets_total: usize,
    /// Ebből ténylegesen letöltött fájlok száma.
    pub assets_downloaded: usize,
    /// A JRE 17 most települt-e (ha már megvolt, `false`).
    pub jre_installed: bool,
}

/// Egy verzió telepítettségi állapota a felülethez.
#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct InstallStatus {
    pub version: String,
    /// Kliens jar + verzió JSON + Fabric loader + asset marker mind megvan.
    pub installed: bool,
    pub fabric_id: Option<String>,
    pub has_fabric: bool,
    pub jre_installed: bool,
    pub mods_count: usize,
}

/// Gyors állapotellenőrzés (nem olvas végig több ezer fájlt).
pub fn check_version(paths: &Paths, version: &str) -> InstallStatus {
    let version = normalize_version(version);
    let fabric_id = fs::read_to_string(paths.fabric_marker(&version))
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let has_fabric = fabric_id
        .as_ref()
        .map(|id| paths.version_json(id).is_file())
        .unwrap_or(false);
    let assets_marker = fs::read_to_string(paths.instance_dir(&version).join("assets-checked.marker"))
        .ok()
        .map(|s| s.trim().to_string());
    let installed = paths.version_json(&version).is_file()
        && paths.version_jar(&version).is_file()
        && has_fabric
        && assets_marker.is_some()
        && assets_marker == fabric_id;
    InstallStatus {
        version: version.clone(),
        installed,
        fabric_id,
        has_fabric,
        jre_installed: java::is_installed(paths),
        mods_count: mods::list_mods(paths, &version).len(),
    }
}

fn short_name(maven_name: &str) -> String {
    let parts: Vec<&str> = maven_name.split(':').collect();
    if parts.len() >= 3 {
        format!("{} {}", parts[1], parts[2])
    } else {
        maven_name.to_string()
    }
}

#[derive(Debug, Clone)]
struct AssetJob {
    hash: String,
    size: u64,
}

/// A teljes telepítési folyamat. Megszakítható a `Reporter`-en átadott
/// jelzővel; megszakításkor `Error::Cancelled`-t ad vissza, a már letöltött
/// fájlok a következő próbáláskor újrahasznosulnak.
pub fn install(
    agent: &ureq::Agent,
    paths: &Paths,
    version: &str,
    abi: Abi,
    reporter: &mut Reporter<'_>,
) -> Result<InstallSummary> {
    let version = normalize_version(version);
    reporter.check()?;
    reporter.log(format!(
        "Telepítés: Minecraft {version} ({}, arch={})",
        abi.id(),
        abi.os_arch()
    ));

    // --- 1. Manifest és verzió JSON -------------------------------------
    emit(reporter, S_MANIFEST, 0.0, "Verziólista lekérése…");
    let manifest = version::fetch_manifest(agent)?;
    reporter.check()?;
    let entry = manifest.find(&version).ok_or_else(|| {
        Error::invalid(format!(
            "a Mojang verziólista nem tartalmazza a {version} verziót"
        ))
    })?;
    let version_url = entry.url.clone();
    let vanilla = version::fetch_version_json(agent, &version_url)?;
    version::validate_version_json(&vanilla)?;
    fs::create_dir_all(paths.version_dir(&version))?;
    fs::write(
        paths.version_json(&version),
        serde_json::to_string_pretty(&vanilla)?,
    )?;
    emit(
        reporter,
        S_MANIFEST,
        1.0,
        format!("Minecraft {version} adatlap kész"),
    );
    if let Some(jv) = &vanilla.java_version {
        reporter.log(format!(
            "Java követelmény: {} (Java {})",
            jv.component, jv.major_version
        ));
    }

    // --- 2. Kliens jar ---------------------------------------------------
    emit(reporter, S_CLIENT, 0.0, "Kliens letöltése…");
    let client = vanilla
        .downloads
        .as_ref()
        .and_then(|d| d.client.as_ref())
        .ok_or_else(|| Error::invalid("a verzió JSON-ban nincs kliens letöltési adat"))?;
    let client_url = client
        .url
        .clone()
        .filter(|u| !u.is_empty())
        .ok_or_else(|| Error::invalid("a kliens letöltési URL hiányzik"))?;
    let client_dest = paths.version_jar(&version);
    net::download(
        agent,
        DownloadSpec {
            url: &client_url,
            dest: &client_dest,
            sha1: client.sha1.as_deref(),
            size: client.size,
        },
        reporter,
    )?;
    emit(
        reporter,
        S_CLIENT,
        1.0,
        format!("Kliens kész ({} MB)", client.size.unwrap_or(0) / 1_048_576),
    );
    reporter.log(format!("Kliens jar: {}", client_dest.display()));

    // --- 3. Könyvtárak ---------------------------------------------------
    let env = Env::android(abi.os_arch());
    let all_libs = version::dedupe_libraries(&version::resolve_libraries(&vanilla, &env));
    // A natív jar-ok (natives-linux, netty epoll) Androidon nem használhatók:
    // a natív GLFW/OpenAL/GL könyvtárakat a Pojav komponensek adják (M2).
    let libs: Vec<_> = all_libs.into_iter().filter(|l| !l.native).collect();
    let lib_total = libs.len();
    emit(
        reporter,
        S_LIBS,
        0.0,
        format!("Könyvtárak letöltése (0/{lib_total})…"),
    );
    for (i, lib) in libs.iter().enumerate() {
        reporter.check()?;
        let dest = paths.library_file(&lib.path);
        if !net::is_valid_file(&dest, lib.size, lib.sha1.as_deref()) {
            net::download(
                agent,
                DownloadSpec {
                    url: &lib.url,
                    dest: &dest,
                    sha1: lib.sha1.as_deref(),
                    size: lib.size,
                },
                reporter,
            )?;
        }
        emit(
            reporter,
            S_LIBS,
            (i + 1) as f64 / lib_total.max(1) as f64,
            format!("Könyvtárak ({}/{lib_total}): {}", i + 1, short_name(&lib.name)),
        );
    }
    reporter.log(format!("{lib_total} könyvtár ellenőrizve/letöltve"));

    // --- 4. Assetek ------------------------------------------------------
    let asset_ref = vanilla
        .asset_index
        .as_ref()
        .ok_or_else(|| Error::invalid("a verzió JSON-ban nincs assetIndex"))?;
    emit(reporter, S_ASSETS, 0.0, "Assetlista letöltése…");
    let index_path = paths.asset_index_file(&asset_ref.id);
    net::download(
        agent,
        DownloadSpec {
            url: &asset_ref.url,
            dest: &index_path,
            sha1: Some(asset_ref.sha1.as_str()),
            size: Some(asset_ref.size),
        },
        reporter,
    )?;
    let index: AssetIndex = serde_json::from_slice(&fs::read(&index_path)?)?;
    let assets_total = index.objects.len();

    // Hiányzó vagy rossz méretű objektumok összegyűjtése (hash szerint
    // egyszer, mert több kulcs is mutathat ugyanarra a hash-re).
    let mut seen: HashSet<String> = HashSet::new();
    let mut pending: Vec<AssetJob> = Vec::new();
    for obj in index.objects.values() {
        if obj.hash.len() < 3 || !seen.insert(obj.hash.clone()) {
            continue;
        }
        let dest = paths.asset_object(&obj.hash);
        let valid = fs::metadata(&dest)
            .map(|m| m.is_file() && (obj.size == 0 || m.len() == obj.size))
            .unwrap_or(false);
        if !valid {
            pending.push(AssetJob {
                hash: obj.hash.clone(),
                size: obj.size,
            });
        }
    }
    pending.sort_by(|a, b| a.hash.cmp(&b.hash));
    let pending_total = pending.len();
    let already = assets_total.saturating_sub(pending_total);
    reporter.log(format!(
        "Assetek: {assets_total} fájl, ebből {pending_total} hiányzik"
    ));

    let mut assets_downloaded = 0usize;
    if pending_total > 0 {
        emit(
            reporter,
            S_ASSETS,
            0.05,
            format!("Assetek letöltése (0/{pending_total})…"),
        );
        let workers = ASSET_WORKERS.min(pending_total).max(1);
        let next = AtomicUsize::new(0);
        let done = AtomicU64::new(0);
        let stop = AtomicBool::new(false);
        let errors: Mutex<Vec<String>> = Mutex::new(Vec::new());
        let shared: Mutex<&mut Reporter<'_>> = Mutex::new(reporter);

        std::thread::scope(|scope| {
            for _ in 0..workers {
                scope.spawn(|| {
                    loop {
                        if stop.load(Ordering::Relaxed) {
                            return;
                        }
                        {
                            let guard = shared.lock().unwrap_or_else(|e| e.into_inner());
                            if guard.cancelled() {
                                return;
                            }
                        }
                        let idx = next.fetch_add(1, Ordering::Relaxed);
                        let Some(job) = pending.get(idx) else {
                            return;
                        };
                        let url = format!("{ASSET_BASE}/{}/{}", &job.hash[..2], job.hash);
                        let dest = paths.asset_object(&job.hash);
                        let result = net::download_with_cancel(
                            agent,
                            DownloadSpec {
                                url: &url,
                                dest: &dest,
                                sha1: Some(job.hash.as_str()),
                                size: Some(job.size),
                            },
                            None,
                            |_| {},
                        );
                        match result {
                            Ok(()) => {
                                let d = done.fetch_add(1, Ordering::Relaxed) + 1;
                                let frac =
                                    0.05 + 0.95 * (d as f64 / pending_total as f64);
                                let mut guard =
                                    shared.lock().unwrap_or_else(|e| e.into_inner());
                                emit(
                                    &mut guard,
                                    S_ASSETS,
                                    frac,
                                    format!("Assetek letöltése ({d}/{pending_total})"),
                                );
                            }
                            Err(Error::Cancelled) => return,
                            Err(e) => {
                                errors
                                    .lock()
                                    .unwrap_or_else(|e| e.into_inner())
                                    .push(format!("{url}: {e}"));
                                stop.store(true, Ordering::Relaxed);
                                return;
                            }
                        }
                    }
                });
            }
        });

        // A `shared` mutex a `reporter`-t kölcsönzi; a scope után újra szabad.
        let first_error = errors.into_inner().unwrap_or_else(|e| e.into_inner()).into_iter().next();
        drop(shared);
        if let Some(message) = first_error {
            return Err(Error::http(format!(
                "asset letöltési hiba: {message}"
            )));
        }
        reporter.check()?;
        assets_downloaded = done.load(Ordering::Relaxed) as usize;
        emit(
            reporter,
            S_ASSETS,
            1.0,
            format!("Assetek kész ({assets_downloaded} letöltve, {already} már megvolt)"),
        );
    } else {
        emit(
            reporter,
            S_ASSETS,
            1.0,
            format!("Minden asset megvan ({assets_total} fájl)"),
        );
    }
    reporter.log(format!(
        "Assetek: {assets_total} fájl ({} MB) ellenőrizve",
        asset_ref.total_size / 1_048_576
    ));

    // --- 5. Fabric loader + profil --------------------------------------
    emit(reporter, S_FABRIC, 0.0, "Fabric loader keresése…");
    reporter.check()?;
    let loader = fabric::latest_loader_version(agent, &version)?;
    let profile = fabric::fetch_profile(agent, &version, &loader)?;
    let fabric_id = fabric::profile_id(&version, &loader, &profile);
    reporter.log(format!("Fabric loader {loader} ({fabric_id})"));
    fs::create_dir_all(paths.version_dir(&fabric_id))?;
    fs::write(
        paths.version_json(&fabric_id),
        serde_json::to_string_pretty(&profile)?,
    )?;
    let flibs = version::dedupe_libraries(&version::resolve_libraries(&profile, &env));
    let flibs: Vec<_> = flibs.into_iter().filter(|l| !l.native).collect();
    let f_total = flibs.len();
    for (i, lib) in flibs.iter().enumerate() {
        reporter.check()?;
        let dest = paths.library_file(&lib.path);
        if !net::is_valid_file(&dest, lib.size, lib.sha1.as_deref()) {
            net::download(
                agent,
                DownloadSpec {
                    url: &lib.url,
                    dest: &dest,
                    sha1: lib.sha1.as_deref(),
                    size: lib.size,
                },
                reporter,
            )?;
        }
        emit(
            reporter,
            S_FABRIC,
            0.05 + 0.95 * ((i + 1) as f64 / f_total.max(1) as f64),
            format!("Fabric ({}/{f_total}): {}", i + 1, short_name(&lib.name)),
        );
    }

    // --- 6. JRE 17 -------------------------------------------------------
    emit(
        reporter,
        S_RUNTIME,
        0.0,
        format!("Java 17 előkészítése ({})…", abi.id()),
    );
    reporter.check()?;
    let jre_installed = java::ensure_installed(agent, paths, abi, reporter)?;
    emit(
        reporter,
        S_RUNTIME,
        1.0,
        "Java 17 kész".to_string(),
    );

    // --- 7. Instance könyvtárak és markerek ------------------------------
    emit(reporter, S_FINAL, 0.0, "Instance könyvtárak létrehozása…");
    paths.ensure_instance_layout(&version)?;
    fs::write(paths.fabric_marker(&version), &fabric_id)?;
    fs::write(
        paths.instance_dir(&version).join("assets-checked.marker"),
        &fabric_id,
    )?;
    emit(
        reporter,
        S_FINAL,
        1.0,
        format!("{version} + Fabric {loader} telepítve"),
    );
    reporter.log(format!(
        "Telepítés kész: Minecraft {version}, Fabric {loader}, {} könyvtár, {} asset",
        lib_total + f_total,
        assets_total
    ));

    Ok(InstallSummary {
        version: version.clone(),
        fabric_id,
        fabric_loader: loader,
        libraries: lib_total + f_total,
        assets_total,
        assets_downloaded,
        jre_installed,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicBool;

    #[test]
    fn check_version_reports_progressively() {
        let dir = tempfile::tempdir().unwrap();
        let paths = Paths::new(dir.path());
        let st = check_version(&paths, "1.20");
        assert!(!st.installed);
        assert!(!st.has_fabric);
        assert!(!st.jre_installed);
        assert_eq!(st.fabric_id, None);
        assert_eq!(st.mods_count, 0);
        assert_eq!(st.version, "1.20");
        // Nem támogatott verzió az alapértelmezettre normalizálódik.
        assert_eq!(check_version(&paths, "1.7.10").version, "1.19.4");
    }

    #[test]
    fn check_version_detects_complete_install() {
        let dir = tempfile::tempdir().unwrap();
        let paths = Paths::new(dir.path());
        let version = "1.19.4";
        let fabric_id = "fabric-loader-0.16.14-1.19.4";
        paths.ensure_instance_layout(version).unwrap();
        fs::create_dir_all(paths.version_dir(version)).unwrap();
        fs::write(paths.version_json(version), "{}").unwrap();
        fs::write(paths.version_jar(version), b"jar").unwrap();
        fs::create_dir_all(paths.version_dir(fabric_id)).unwrap();
        fs::write(paths.version_json(fabric_id), "{}").unwrap();
        fs::write(paths.fabric_marker(version), fabric_id).unwrap();
        // Asset marker nélkül még nem teljes.
        assert!(!check_version(&paths, version).installed);
        assert!(check_version(&paths, version).has_fabric);
        fs::write(
            paths.instance_dir(version).join("assets-checked.marker"),
            fabric_id,
        )
        .unwrap();
        let st = check_version(&paths, version);
        assert!(st.installed);
        assert_eq!(st.fabric_id.as_deref(), Some(fabric_id));
    }

    #[test]
    fn cancelled_install_stops_early() {
        // A hálózatra nem támaszkodunk: már a legelején megszakítjuk.
        let dir = tempfile::tempdir().unwrap();
        let paths = Paths::new(dir.path());
        let agent = net::agent().unwrap();
        let cancel = AtomicBool::new(true);
        let mut events = Vec::new();
        let mut emit_fn = |e| events.push(e);
        let mut rep = Reporter::new(&mut emit_fn, Some(&cancel));
        let err = install(&agent, &paths, "1.20.1", Abi::Arm64, &mut rep).unwrap_err();
        assert!(matches!(err, Error::Cancelled));
        assert!(events.is_empty());
    }
}
