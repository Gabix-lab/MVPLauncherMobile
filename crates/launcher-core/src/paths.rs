//! A launcher könyvtárszerkezete. A desktop launcher elrendezését követi
//! (versions / libraries / assets / instances / runtime), hogy a fogalmak
//! ugyanazok legyenek, csak a gyökérkönyvtár más (Androidon az app privát
//! `filesDir`-ja).

use std::fs;
use std::io;
use std::path::{Path, PathBuf};

pub const DEFAULT_VERSION: &str = "1.19.4";
pub const SUPPORTED_VERSIONS: [&str; 3] = ["1.19.4", "1.20", "1.20.1"];

/// A támogatott verziók egyikére normalizál (kis/nagybetűtől függetlenül),
/// egyébként az alapértelmezett (`1.19.4`) verziót adja vissza.
pub fn normalize_version(version: &str) -> String {
    let trimmed = version.trim();
    for supported in SUPPORTED_VERSIONS {
        if supported.eq_ignore_ascii_case(trimmed) {
            return supported.to_string();
        }
    }
    DEFAULT_VERSION.to_string()
}

pub fn is_supported_version(version: &str) -> bool {
    let trimmed = version.trim();
    SUPPORTED_VERSIONS
        .iter()
        .any(|v| v.eq_ignore_ascii_case(trimmed))
}

/// Az instance gyökérben létrehozandó alap könyvtárak (a desktop
/// `GameInstance.StandardDirectories` listájával egyezően).
const STANDARD_INSTANCE_DIRS: [&str; 9] = [
    "mods",
    "config",
    "logs",
    "resourcepacks",
    "shaderpacks",
    "saves",
    "crash-reports",
    "screenshots",
    "debug",
];

#[derive(Debug, Clone)]
pub struct Paths {
    root: PathBuf,
}

impl Paths {
    pub fn new(root: impl Into<PathBuf>) -> Self {
        Self { root: root.into() }
    }

    pub fn root(&self) -> &Path {
        &self.root
    }

    pub fn settings_file(&self) -> PathBuf {
        self.root.join("settings.json")
    }

    pub fn versions_dir(&self) -> PathBuf {
        self.root.join("versions")
    }

    pub fn version_dir(&self, id: &str) -> PathBuf {
        self.versions_dir().join(id)
    }

    pub fn version_json(&self, id: &str) -> PathBuf {
        self.version_dir(id).join(format!("{id}.json"))
    }

    pub fn version_jar(&self, id: &str) -> PathBuf {
        self.version_dir(id).join(format!("{id}.jar"))
    }

    pub fn natives_dir(&self, id: &str) -> PathBuf {
        self.version_dir(id).join("natives")
    }

    pub fn libraries_dir(&self) -> PathBuf {
        self.root.join("libraries")
    }

    /// Egy maven-stílusú relatív útvonal (`org/lwjgl/.../lib.jar`) helye.
    pub fn library_file(&self, relative: &str) -> PathBuf {
        self.libraries_dir().join(relative)
    }

    pub fn assets_dir(&self) -> PathBuf {
        self.root.join("assets")
    }

    pub fn assets_indexes_dir(&self) -> PathBuf {
        self.assets_dir().join("indexes")
    }

    pub fn assets_objects_dir(&self) -> PathBuf {
        self.assets_dir().join("objects")
    }

    pub fn asset_index_file(&self, id: &str) -> PathBuf {
        self.assets_indexes_dir().join(format!("{id}.json"))
    }

    /// `assets/objects/<hash első 2 karaktere>/<hash>`
    pub fn asset_object(&self, hash: &str) -> PathBuf {
        let prefix = hash.get(0..2).unwrap_or("_");
        self.assets_objects_dir().join(prefix).join(hash)
    }

    pub fn log_configs_dir(&self) -> PathBuf {
        self.assets_dir().join("log_configs")
    }

    pub fn instances_dir(&self) -> PathBuf {
        self.root.join("instances")
    }

    /// A játék saját könyvtára (`--gameDir`) az adott MC verzióhoz.
    pub fn instance_dir(&self, version: &str) -> PathBuf {
        self.instances_dir().join(version)
    }

    pub fn mods_dir(&self, version: &str) -> PathBuf {
        self.instance_dir(version).join("mods")
    }

    pub fn disabled_mods_dir(&self, version: &str) -> PathBuf {
        self.instance_dir(version).join("mods-disabled")
    }

    pub fn fabric_marker(&self, version: &str) -> PathBuf {
        self.instance_dir(version).join("fabric-version.marker")
    }

    pub fn runtime_root(&self) -> PathBuf {
        self.root.join("runtime")
    }

    pub fn jre_dir(&self) -> PathBuf {
        self.runtime_root().join("jre17")
    }

    pub fn jre_marker(&self) -> PathBuf {
        self.jre_dir().join(".mvp-installed")
    }

    pub fn jvm_library(&self) -> PathBuf {
        self.jre_dir().join("lib").join("server").join("libjvm.so")
    }

    pub fn jli_library(&self) -> PathBuf {
        self.jre_dir().join("lib").join("libjli.so")
    }

    /// Létrehozza az instance alap könyvtárait (nem töröl semmit).
    pub fn ensure_instance_layout(&self, version: &str) -> io::Result<()> {
        let base = self.instance_dir(version);
        fs::create_dir_all(&base)?;
        for dir in STANDARD_INSTANCE_DIRS {
            fs::create_dir_all(base.join(dir))?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_versions() {
        assert_eq!(normalize_version("1.20"), "1.20");
        assert_eq!(normalize_version(" 1.20.1 "), "1.20.1");
        assert_eq!(normalize_version("1.19.4"), "1.19.4");
        assert_eq!(normalize_version("1.21"), DEFAULT_VERSION);
        assert_eq!(normalize_version(""), DEFAULT_VERSION);
        assert!(is_supported_version("1.20.1"));
        assert!(!is_supported_version("1.12.2"));
    }

    #[test]
    fn layout_paths() {
        let p = Paths::new("/data/app/mvp");
        assert_eq!(p.settings_file(), Path::new("/data/app/mvp/settings.json"));
        assert_eq!(
            p.version_json("1.19.4"),
            Path::new("/data/app/mvp/versions/1.19.4/1.19.4.json")
        );
        assert_eq!(
            p.version_jar("1.19.4"),
            Path::new("/data/app/mvp/versions/1.19.4/1.19.4.jar")
        );
        assert_eq!(
            p.asset_object("abcdef0123"),
            Path::new("/data/app/mvp/assets/objects/ab/abcdef0123")
        );
        assert_eq!(
            p.instance_dir("1.20"),
            Path::new("/data/app/mvp/instances/1.20")
        );
        assert_eq!(
            p.mods_dir("1.20"),
            Path::new("/data/app/mvp/instances/1.20/mods")
        );
    }
}
