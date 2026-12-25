//! Modok kezelése az instance `mods/` és `mods-disabled/` könyvtáraiban.
//! A kikapcsolt modok egyszerűen a `mods-disabled/` mappába kerülnek, így a
//! Fabric csak az engedélyezetteket tölti be; ehhez nem kell a desktop
//! `InstanceProfile` szerkezetét utánozni.

use crate::error::{Error, Result};
use crate::paths::Paths;
use serde::Serialize;
use std::fs::{self, File};
use std::io::Read;
use std::path::Path;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ModEntry {
    /// Fájlnév (pl. `sodium-fabric-mc1.20.1-0.5.13.jar`).
    pub file: String,
    /// Megjelenítendő név (`fabric.mod.json` `name`, vagy a fájlnév).
    pub name: String,
    /// Mod azonosító (`fabric.mod.json` `id`).
    pub mod_id: String,
    /// Mod verzió (`fabric.mod.json` `version`).
    pub version: String,
    pub enabled: bool,
    pub size: u64,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ModMeta {
    pub id: String,
    pub name: String,
    pub version: String,
}

/// Biztonságos fájlnév: nincs benne elválasztó, `..`, és `.jar`-ra végződik.
pub fn is_safe_mod_file(name: &str) -> bool {
    !name.is_empty()
        && !name.contains('/')
        && !name.contains('\\')
        && !name.contains("..")
        && !name.contains(':')
        && name.to_ascii_lowercase().ends_with(".jar")
}

/// `fabric.mod.json` (vagy `quilt.mod.json`) olvasása a jar-ból. Hibánál
/// üres metaadatot ad vissza (a fájlnévből származó névvel a hívó tölti ki).
pub fn read_mod_meta(path: &Path) -> ModMeta {
    let Ok(file) = File::open(path) else {
        return ModMeta::default();
    };
    let Ok(mut archive) = zip::ZipArchive::new(file) else {
        return ModMeta::default();
    };

    let mut text = String::new();
    for candidate in ["fabric.mod.json", "quilt.mod.json"] {
        if let Ok(mut entry) = archive.by_name(candidate) {
            if entry.read_to_string(&mut text).is_ok() {
                break;
            }
            text.clear();
        }
    }
    if text.is_empty() {
        return ModMeta::default();
    }

    let Ok(value) = serde_json::from_str::<serde_json::Value>(&text) else {
        return ModMeta::default();
    };
    // Quilt: {"quilt_loader": {"id": ..., "version": ...}}
    let root = value.get("quilt_loader").unwrap_or(&value);
    let str_field = |key: &str| -> String {
        match root.get(key) {
            Some(serde_json::Value::String(s)) => s.clone(),
            Some(serde_json::Value::Number(n)) => n.to_string(),
            _ => String::new(),
        }
    };
    ModMeta {
        id: str_field("id"),
        name: str_field("name"),
        version: str_field("version"),
    }
}

fn entry_for(file_name: &str, path: &Path, enabled: bool) -> ModEntry {
    let size = fs::metadata(path).map(|m| m.len()).unwrap_or(0);
    let meta = read_mod_meta(path);
    ModEntry {
        file: file_name.to_string(),
        name: if meta.name.is_empty() {
            file_name.to_string()
        } else {
            meta.name
        },
        mod_id: meta.id,
        version: meta.version,
        enabled,
        size,
    }
}

fn scan_dir(dir: &Path, enabled: bool, out: &mut Vec<ModEntry>) {
    let Ok(entries) = fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        let path = entry.path();
        if !path.is_file() {
            continue;
        }
        let Some(name) = path.file_name().and_then(|n| n.to_str()) else {
            continue;
        };
        if !name.to_ascii_lowercase().ends_with(".jar") {
            continue;
        }
        out.push(entry_for(name, &path, enabled));
    }
}

/// Az adott MC verzióhoz tartozó összes mod (engedélyezett és kikapcsolt),
/// név szerint rendezve.
pub fn list_mods(paths: &Paths, version: &str) -> Vec<ModEntry> {
    let mut out = Vec::new();
    scan_dir(&paths.mods_dir(version), true, &mut out);
    scan_dir(&paths.disabled_mods_dir(version), false, &mut out);
    out.sort_by(|a, b| {
        a.name
            .to_ascii_lowercase()
            .cmp(&b.name.to_ascii_lowercase())
            .then_with(|| a.file.cmp(&b.file))
    });
    out
}

fn move_file(from: &Path, to: &Path) -> Result<()> {
    if let Some(parent) = to.parent() {
        fs::create_dir_all(parent)?;
    }
    if to.exists() {
        fs::remove_file(to)?;
    }
    match fs::rename(from, to) {
        Ok(()) => Ok(()),
        Err(_) => {
            // Ha az átnevezés nem megy (pl. eltérő köteten), másolunk.
            fs::copy(from, to)?;
            fs::remove_file(from)?;
            Ok(())
        }
    }
}

/// Mod ki-/bekapcsolása (áthelyezés a `mods/` és a `mods-disabled/` között).
/// Visszaadja az új állapotot (`true` = engedélyezett).
pub fn toggle_mod(paths: &Paths, version: &str, file: &str) -> Result<bool> {
    if !is_safe_mod_file(file) {
        return Err(Error::invalid(format!("érvénytelen mod fájlnév: {file}")));
    }
    let enabled_path = paths.mods_dir(version).join(file);
    let disabled_path = paths.disabled_mods_dir(version).join(file);
    if enabled_path.is_file() {
        move_file(&enabled_path, &disabled_path)?;
        Ok(false)
    } else if disabled_path.is_file() {
        move_file(&disabled_path, &enabled_path)?;
        Ok(true)
    } else {
        Err(Error::other(format!("nincs ilyen mod: {file}")))
    }
}

/// Mod törlése (engedélyezett vagy kikapcsolt állapotból).
pub fn delete_mod(paths: &Paths, version: &str, file: &str) -> Result<()> {
    if !is_safe_mod_file(file) {
        return Err(Error::invalid(format!("érvénytelen mod fájlnév: {file}")));
    }
    let mut removed = false;
    for path in [
        paths.mods_dir(version).join(file),
        paths.disabled_mods_dir(version).join(file),
    ] {
        if path.is_file() {
            fs::remove_file(&path)?;
            removed = true;
        }
    }
    if removed {
        Ok(())
    } else {
        Err(Error::other(format!("nincs ilyen mod: {file}")))
    }
}

/// Mod bemásolása a `mods/` könyvtárba (pl. Modrinth letöltés után).
/// Visszaadja a létrehozott fájl útvonalát.
pub fn install_mod_bytes(paths: &Paths, version: &str, file_name: &str, bytes: &[u8]) -> Result<std::path::PathBuf> {
    if !is_safe_mod_file(file_name) {
        return Err(Error::invalid(format!(
            "érvénytelen mod fájlnév: {file_name}"
        )));
    }
    let dir = paths.mods_dir(version);
    fs::create_dir_all(&dir)?;
    let dest = dir.join(file_name);
    let part = dir.join(format!("{file_name}.part"));
    fs::write(&part, bytes)?;
    if dest.exists() {
        fs::remove_file(&dest)?;
    }
    fs::rename(&part, &dest)?;
    Ok(dest)
}

/// Mod bejegyzés egy adott verzióhoz (telepítés utáni visszajelzéshez).
pub fn find_mod(paths: &Paths, version: &str, file_name: &str) -> Option<ModEntry> {
    list_mods(paths, version).into_iter().find(|m| m.file == file_name)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn make_mod_jar(path: &Path, id: &str, name: &str, version: &str) {
        use std::io::Write;
        let file = File::create(path).unwrap();
        let mut zip = zip::ZipWriter::new(file);
        let options = zip::write::SimpleFileOptions::default();
        zip.start_file("fabric.mod.json", options).unwrap();
        let json = format!(
            r#"{{"schemaVersion": 1, "id": "{id}", "version": "{version}", "name": "{name}"}}"#
        );
        zip.write_all(json.as_bytes()).unwrap();
        zip.finish().unwrap();
    }

    #[test]
    fn safe_file_names() {
        assert!(is_safe_mod_file("sodium.jar"));
        assert!(is_safe_mod_file("Xaeros_Minimap_25.2.10_Fabric_1.20.1.jar"));
        assert!(!is_safe_mod_file("../evil.jar"));
        assert!(!is_safe_mod_file("sub/mod.jar"));
        assert!(!is_safe_mod_file("mod.zip"));
        assert!(!is_safe_mod_file("C:\\mod.jar"));
        assert!(!is_safe_mod_file(""));
    }

    #[test]
    fn lists_toggles_and_deletes_mods() {
        let dir = tempfile::tempdir().unwrap();
        let paths = Paths::new(dir.path());
        let version = "1.20.1";
        paths.ensure_instance_layout(version).unwrap();

        make_mod_jar(
            &paths.mods_dir(version).join("sodium.jar"),
            "sodium",
            "Sodium",
            "0.5.13",
        );
        let meta = read_mod_meta(&paths.mods_dir(version).join("sodium.jar"));
        assert_eq!(meta.name, "Sodium");
        assert_eq!(meta.id, "sodium");
        assert_eq!(meta.version, "0.5.13");
        // Rossz jar: fájlnévből származó névvel jelenik meg.
        fs::write(paths.mods_dir(version).join("broken.jar"), b"nem zip").unwrap();

        let mods = list_mods(&paths, version);
        assert_eq!(mods.len(), 2);
        let sodium = mods.iter().find(|m| m.file == "sodium.jar").unwrap();
        assert_eq!(sodium.name, "Sodium");
        assert_eq!(sodium.mod_id, "sodium");
        assert_eq!(sodium.version, "0.5.13");
        assert!(sodium.enabled);
        let broken = mods.iter().find(|m| m.file == "broken.jar").unwrap();
        assert_eq!(broken.name, "broken.jar");
        assert!(broken.enabled);

        // Kikapcsolás → mods-disabled, lista tükrözi.
        assert!(!toggle_mod(&paths, version, "sodium.jar").unwrap());
        assert!(!paths.mods_dir(version).join("sodium.jar").exists());
        assert!(paths.disabled_mods_dir(version).join("sodium.jar").is_file());
        let mods = list_mods(&paths, version);
        assert!(!mods.iter().find(|m| m.file == "sodium.jar").unwrap().enabled);

        // Visszakapcsolás.
        assert!(toggle_mod(&paths, version, "sodium.jar").unwrap());
        assert!(paths.mods_dir(version).join("sodium.jar").is_file());

        // Törlés.
        delete_mod(&paths, version, "broken.jar").unwrap();
        assert_eq!(list_mods(&paths, version).len(), 1);
        assert!(delete_mod(&paths, version, "nincs.jar").is_err());
        assert!(delete_mod(&paths, version, "../sodium.jar").is_err());
        assert!(toggle_mod(&paths, version, "../sodium.jar").is_err());
    }

    #[test]
    fn installs_mod_bytes() {
        let dir = tempfile::tempdir().unwrap();
        let paths = Paths::new(dir.path());
        let version = "1.19.4";
        paths.ensure_instance_layout(version).unwrap();
        let fake_jar = b"PK\x05\x06 ne legyen valodi zip";
        let dest = install_mod_bytes(&paths, version, "ujmod.jar", fake_jar).unwrap();
        assert!(dest.is_file());
        let entry = find_mod(&paths, version, "ujmod.jar").unwrap();
        assert!(entry.enabled);
        assert_eq!(entry.size, fake_jar.len() as u64);
        assert!(install_mod_bytes(&paths, version, "../x.jar", fake_jar).is_err());
    }
}
