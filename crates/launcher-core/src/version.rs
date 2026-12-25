//! Mojang verzió-manifest és verzió JSON (1.19.4 / 1.20 / 1.20.1), valamint a
//! Fabric profilok által is használt könyvtár-feloldás, szabály- és
//! argumentum-kiértékelés.

use crate::error::{Error, Result};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;

pub const VERSION_MANIFEST_URL: &str =
    "https://piston-meta.mojang.com/mc/game/version_manifest_v2.json";
pub const LIBRARIES_BASE: &str = "https://libraries.minecraft.net/";

/// A futtató környezet a szabályokhoz. Androidon `os = "linux"`.
#[derive(Debug, Clone, Copy)]
pub struct Env {
    pub os: &'static str,
    pub arch: &'static str,
}

impl Env {
    /// `arch`: `"arm64"`, `"arm"`, `"x86_64"` vagy `"x86"` (a Mojang szabályok
    /// `x86`-ot használnak a 32 bites x86-ra).
    pub fn android(arch: &'static str) -> Self {
        Self { os: "linux", arch: arch }
    }

    pub fn linux_x86_64() -> Self {
        Self { os: "linux", arch: "x86_64" }
    }
}

// ---------------------------------------------------------------------------
// Manifest
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Deserialize)]
pub struct VersionManifest {
    pub versions: Vec<ManifestEntry>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct ManifestEntry {
    pub id: String,
    pub url: String,
    #[serde(default)]
    pub sha1: Option<String>,
    #[serde(rename = "type", default)]
    pub kind: Option<String>,
}

impl VersionManifest {
    pub fn find(&self, id: &str) -> Option<&ManifestEntry> {
        self.versions.iter().find(|v| v.id == id)
    }
}

// ---------------------------------------------------------------------------
// Verzió JSON
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", default)]
pub struct VersionJson {
    pub id: String,
    #[serde(rename = "type")]
    pub kind: String,
    pub inherits_from: Option<String>,
    pub main_class: String,
    pub assets: Option<String>,
    pub asset_index: Option<AssetIndexRef>,
    pub downloads: Option<Downloads>,
    pub java_version: Option<JavaVersion>,
    pub libraries: Vec<Library>,
    pub arguments: Option<Arguments>,
    pub logging: Option<Logging>,
    /// Régi (1.12-ig használt) argumentumformátum; a támogatott verziók
    /// `arguments` mezőt használnak, de a mezőt elfogadjuk.
    pub minecraft_arguments: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", default)]
pub struct AssetIndexRef {
    pub id: String,
    pub sha1: String,
    pub size: u64,
    pub total_size: u64,
    pub url: String,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(default)]
pub struct Downloads {
    pub client: Option<Artifact>,
    pub server: Option<Artifact>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", default)]
pub struct JavaVersion {
    pub component: String,
    pub major_version: i32,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(default)]
pub struct Library {
    pub name: String,
    pub downloads: Option<LibraryDownloads>,
    pub natives: Option<HashMap<String, String>>,
    pub rules: Option<Vec<Rule>>,
    /// Fabric maven könyvtáraknál a maven repo alap URL-je.
    pub url: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(default)]
pub struct LibraryDownloads {
    pub artifact: Option<Artifact>,
    pub classifiers: Option<HashMap<String, Artifact>>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(default)]
pub struct Artifact {
    pub path: Option<String>,
    pub url: Option<String>,
    pub sha1: Option<String>,
    pub size: Option<u64>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(default)]
pub struct Rule {
    pub action: String,
    pub os: Option<OsRule>,
    pub features: Option<HashMap<String, bool>>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(default)]
pub struct OsRule {
    pub name: Option<String>,
    pub version: Option<String>,
    pub arch: Option<String>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(default)]
pub struct Arguments {
    pub game: Vec<ArgumentEntry>,
    pub jvm: Vec<ArgumentEntry>,
}

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(untagged)]
pub enum ArgumentEntry {
    Plain(String),
    Conditional {
        rules: Vec<Rule>,
        value: OneOrMany,
    },
}

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(untagged)]
pub enum OneOrMany {
    One(String),
    Many(Vec<String>),
}

impl OneOrMany {
    fn push_into(&self, out: &mut Vec<String>) {
        match self {
            OneOrMany::One(s) => out.push(s.clone()),
            OneOrMany::Many(v) => out.extend(v.iter().cloned()),
        }
    }
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(default)]
pub struct Logging {
    pub client: Option<LoggingClient>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(rename_all = "camelCase", default)]
pub struct LoggingClient {
    pub argument: Option<String>,
    pub file: Option<LogFile>,
    #[serde(rename = "type")]
    pub kind: Option<String>,
}

/// A `logging.client.file` bejegyzés (a log4j konfiguráció fájlja).
#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(default)]
pub struct LogFile {
    pub id: Option<String>,
    pub sha1: Option<String>,
    pub size: Option<u64>,
    pub url: Option<String>,
    pub path: Option<String>,
}

// ---------------------------------------------------------------------------
// Letöltés
// ---------------------------------------------------------------------------

pub fn fetch_manifest(agent: &ureq::Agent) -> Result<VersionManifest> {
    let value = crate::net::get_json(agent, VERSION_MANIFEST_URL)?;
    let manifest: VersionManifest = serde_json::from_value(value)?;
    Ok(manifest)
}

pub fn fetch_version_json(agent: &ureq::Agent, url: &str) -> Result<VersionJson> {
    let value = crate::net::get_json(agent, url)?;
    Ok(serde_json::from_value(value)?)
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
pub struct AssetIndex {
    #[serde(default)]
    pub objects: HashMap<String, AssetObject>,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
pub struct AssetObject {
    pub hash: String,
    pub size: u64,
}

// ---------------------------------------------------------------------------
// Szabályok
// ---------------------------------------------------------------------------

/// Egyszerű minta-illesztés a Mojang `os.arch` / `os.version` szabályaihoz:
/// `^...$` horgonyok lecsupaszítása után pontos egyezés, `^valami\.` kezdetű
/// mintáknál prefix egyezés. A támogatott verziókban csak `^10\.` és `x86`
/// fordul elő.
fn pattern_matches(pattern: &str, value: &str) -> bool {
    let p = pattern.trim();
    if let Some(stripped) = p.strip_prefix('^').and_then(|s| s.strip_suffix('$')) {
        return stripped == value;
    }
    if let Some(stripped) = p.strip_prefix('^').and_then(|s| s.strip_suffix("\\.")) {
        return value == stripped || value.starts_with(&format!("{stripped}."));
    }
    if let Some(stripped) = p.strip_prefix('^') {
        return value.starts_with(stripped.trim_end_matches('\\'));
    }
    p == value
}

fn rule_matches(rule: &Rule, env: &Env) -> bool {
    if let Some(os) = &rule.os {
        if let Some(name) = &os.name {
            if !name.eq_ignore_ascii_case(env.os) {
                return false;
            }
        }
        if let Some(arch) = &os.arch {
            if !pattern_matches(arch, env.arch) {
                return false;
            }
        }
        // Az `os.version` (pl. Windows 10) a linux/Android környezetre nem
        // értelmezhető, ezek a szabályok sosem illeszkednek.
        if let Some(version) = &os.version {
            if !pattern_matches(version, "") {
                return false;
            }
        }
    }
    if let Some(features) = &rule.features {
        // Nálunk egyik kliens-feature sem aktív (demo, custom resolution, …).
        if features.values().any(|v| *v) {
            return false;
        }
    }
    true
}

/// A Mojang szabálylista kiértékelése: ha nincs szabály, engedélyezett;
/// különben az utolsó illeszkedő szabály dönt, alapból tiltott.
pub fn rules_allow(rules: Option<&[Rule]>, env: &Env) -> bool {
    let Some(rules) = rules else {
        return true;
    };
    if rules.is_empty() {
        return true;
    }
    let mut allowed = false;
    for rule in rules {
        if rule_matches(rule, env) {
            allowed = rule.action.eq_ignore_ascii_case("allow");
        }
    }
    allowed
}

pub fn collect_arguments(entries: &[ArgumentEntry], env: &Env) -> Vec<String> {
    let mut out = Vec::new();
    for entry in entries {
        match entry {
            ArgumentEntry::Plain(s) => out.push(s.clone()),
            ArgumentEntry::Conditional { rules, value } => {
                if rules_allow(Some(rules), env) {
                    value.push_into(&mut out);
                }
            }
        }
    }
    out
}

// ---------------------------------------------------------------------------
// Maven koordináták
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MavenCoord {
    pub group: String,
    pub artifact: String,
    pub version: String,
    pub classifier: Option<String>,
    pub ext: String,
}

impl MavenCoord {
    /// `org.lwjgl:lwjgl:3.3.1:natives-linux` → `org/lwjgl/lwjgl/3.3.1/lwjgl-3.3.1-natives-linux.jar`
    pub fn path(&self) -> String {
        let file = match &self.classifier {
            Some(c) => format!("{}-{}-{}.{}", self.artifact, self.version, c, self.ext),
            None => format!("{}-{}.{}", self.artifact, self.version, self.ext),
        };
        format!(
            "{}/{}/{}/{}",
            self.group.replace('.', "/"),
            self.artifact,
            self.version,
            file
        )
    }

    pub fn is_native(&self) -> bool {
        let classifier_native = self
            .classifier
            .as_deref()
            .map(|c| c.starts_with("natives-") || c.starts_with("linux-"))
            .unwrap_or(false);
        let netty_native = self.group == "io.netty" && self.artifact.starts_with("netty-transport-native");
        classifier_native || netty_native
    }
}

/// Maven koordináta értelmezése: `group:artifact:version[:classifier][@ext]`.
pub fn parse_maven(name: &str) -> Option<MavenCoord> {
    let (coords, ext) = match name.rsplit_once('@') {
        Some((c, e)) => (c, e.to_string()),
        None => (name, "jar".to_string()),
    };
    let parts: Vec<&str> = coords.split(':').collect();
    if parts.len() < 3 || parts.len() > 4 {
        return None;
    }
    let valid = |s: &str| {
        !s.is_empty()
            && !s.contains('/')
            && !s.contains('\\')
            && !s.contains("..")
            && !s.contains(' ')
    };
    if !parts.iter().all(|p| valid(p)) || !valid(&ext) {
        return None;
    }
    Some(MavenCoord {
        group: parts[0].to_string(),
        artifact: parts[1].to_string(),
        version: parts[2].to_string(),
        classifier: parts.get(3).map(|s| s.to_string()),
        ext,
    })
}

pub fn maven_path(name: &str) -> Option<String> {
    parse_maven(name).map(|c| c.path())
}

// ---------------------------------------------------------------------------
// Könyvtár-feloldás
// ---------------------------------------------------------------------------

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ResolvedLibrary {
    /// Eredeti maven név (`group:artifact:version[:classifier]`).
    pub name: String,
    /// Relatív útvonal a `libraries/` alatt.
    pub path: String,
    /// Teljes letöltési URL.
    pub url: String,
    pub sha1: Option<String>,
    pub size: Option<u64>,
    /// Natív (natives-* / linux-* classifier, netty natív) jar: Androidon nem
    /// használjuk, ezért nem kerül a classpath-ra.
    pub native: bool,
    /// `org.lwjgl:*` csoport: Androidon a Pojav féle LWJGL cseréli.
    pub lwjgl: bool,
}

impl ResolvedLibrary {
    pub fn group(&self) -> &str {
        self.name.split(':').next().unwrap_or("")
    }
}

fn join_url(base: &str, path: &str) -> String {
    let base = base.trim_end_matches('/');
    format!("{base}/{path}")
}

/// A verzió (vagy Fabric profil) könyvtárainak feloldása a megadott
/// környezetre. A natív jar-ok is bekerülnek a listába (`native = true`),
/// hogy a telepítő letölthesse őket, de a classpath-ból kimaradnak.
pub fn resolve_libraries(version: &VersionJson, env: &Env) -> Vec<ResolvedLibrary> {
    let mut out = Vec::new();
    for lib in &version.libraries {
        if !rules_allow(lib.rules.as_deref(), env) {
            continue;
        }
        let coord = parse_maven(&lib.name);
        let native = coord.as_ref().map(|c| c.is_native()).unwrap_or(false);
        let lwjgl = coord
            .as_ref()
            .map(|c| c.group == "org.lwjgl")
            .unwrap_or(false);

        if let Some(artifact) = lib.downloads.as_ref().and_then(|d| d.artifact.as_ref()) {
            let Some(path) = artifact
                .path
                .clone()
                .or_else(|| coord.as_ref().map(|c| c.path()))
            else {
                continue;
            };
            let Some(url) = artifact.url.clone().filter(|u| !u.trim().is_empty()) else {
                continue;
            };
            out.push(ResolvedLibrary {
                name: lib.name.clone(),
                path,
                url,
                sha1: artifact.sha1.clone().filter(|s| !s.is_empty()),
                size: artifact.size,
                native,
                lwjgl,
            });
        } else if let Some(coord) = &coord {
            // Fabric maven könyvtár: nincs `downloads`, az URL a `url` mezőből
            // (alapértelmezés: Mojang libraries) és a koordinátából áll össze.
            let base = lib
                .url
                .clone()
                .filter(|u| !u.trim().is_empty())
                .unwrap_or_else(|| LIBRARIES_BASE.to_string());
            let path = coord.path();
            let url = join_url(&base, &path);
            out.push(ResolvedLibrary {
                name: lib.name.clone(),
                path,
                url,
                sha1: None,
                size: None,
                native,
                lwjgl,
            });
        }
    }
    out
}

/// A letöltési lista duplikátumainak kiszűrése (azonos relatív útvonal).
pub fn dedupe_libraries(libs: &[ResolvedLibrary]) -> Vec<ResolvedLibrary> {
    let mut seen = std::collections::HashSet::new();
    let mut out = Vec::with_capacity(libs.len());
    for lib in libs {
        if seen.insert(lib.path.clone()) {
            out.push(lib.clone());
        }
    }
    out
}

/// A Fabric profil `inheritsFrom` mezőjének ellenőrzése.
pub fn validate_version_json(v: &VersionJson) -> Result<()> {
    if v.main_class.trim().is_empty() {
        return Err(Error::invalid(format!(
            "a verzió JSON-ban nincs mainClass (id: {})",
            v.id
        )));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn rule(action: &str, os_name: Option<&str>, arch: Option<&str>) -> Rule {
        Rule {
            action: action.to_string(),
            os: Some(OsRule {
                name: os_name.map(|s| s.to_string()),
                version: None,
                arch: arch.map(|s| s.to_string()),
            }),
            features: None,
        }
    }

    #[test]
    fn rules_follow_mojang_semantics() {
        let env = Env::linux_x86_64();
        // Nincs szabály → engedélyezett.
        assert!(rules_allow(None, &env));
        assert!(rules_allow(Some(&[]), &env));
        // allow linux → engedélyezett linuxon, tiltott windows-on.
        let r = vec![rule("allow", Some("linux"), None)];
        assert!(rules_allow(Some(&r), &env));
        assert!(!rules_allow(Some(&r), &Env { os: "windows", arch: "x86_64" }));
        // allow osx → nem linux.
        let r = vec![rule("allow", Some("osx"), None)];
        assert!(!rules_allow(Some(&r), &env));
        // arch x86: 32 bites x86-on igen, x86_64-en nem.
        let r = vec![rule("allow", None, Some("x86"))];
        assert!(!rules_allow(Some(&r), &env));
        assert!(rules_allow(Some(&r), &Env { os: "linux", arch: "x86" }));
        // allow linux, majd disallow linux+arch x86 → x86-on tiltott.
        let r = vec![
            rule("allow", Some("linux"), None),
            rule("disallow", Some("linux"), Some("x86")),
        ];
        assert!(rules_allow(Some(&r), &env));
        assert!(!rules_allow(Some(&r), &Env { os: "linux", arch: "x86" }));
        // features: is_demo_user=true → nem illeszkedik.
        let r = vec![Rule {
            action: "allow".into(),
            os: None,
            features: Some(HashMap::from([("is_demo_user".to_string(), true)])),
        }];
        assert!(!rules_allow(Some(&r), &env));
        // features: is_demo_user=false → illeszkedik.
        let r = vec![Rule {
            action: "allow".into(),
            os: None,
            features: Some(HashMap::from([("is_demo_user".to_string(), false)])),
        }];
        assert!(rules_allow(Some(&r), &env));
    }

    #[test]
    fn os_version_rule_never_matches_linux() {
        let rule = Rule {
            action: "allow".into(),
            os: Some(OsRule {
                name: Some("windows".into()),
                version: Some("^10\\.".into()),
                arch: None,
            }),
            features: None,
        };
        assert!(!rules_allow(Some(&[rule.clone()]), &Env::linux_x86_64()));
        let rule = Rule {
            os: Some(OsRule {
                name: None,
                version: Some("^10\\.".into()),
                arch: None,
            }),
            ..rule
        };
        assert!(!rules_allow(Some(&[rule]), &Env::linux_x86_64()));
    }

    #[test]
    fn arguments_are_conditionally_collected() {
        let entries: Vec<ArgumentEntry> = serde_json::from_str(
            r#"[
                "--username", "${auth_player_name}",
                {"rules": [{"action": "allow", "os": {"name": "osx"}}], "value": ["-XstartOnFirstThread"]},
                {"rules": [{"action": "allow", "os": {"name": "linux"}}], "value": ["-Dlinux=true"]},
                {"rules": [{"action": "allow", "features": {"is_demo_user": true}}], "value": "--demo"},
                {"rules": [{"action": "allow", "os": {"arch": "x86"}}], "value": ["-Xss1M", "-XX:+UseSerialGC"]}
            ]"#,
        )
        .unwrap();
        let args = collect_arguments(&entries, &Env::linux_x86_64());
        assert_eq!(
            args,
            vec!["--username", "${auth_player_name}", "-Dlinux=true"]
        );
    }

    #[test]
    fn parses_maven_coordinates() {
        let c = parse_maven("org.lwjgl:lwjgl:3.3.1:natives-linux").unwrap();
        assert_eq!(
            c.path(),
            "org/lwjgl/lwjgl/3.3.1/lwjgl-3.3.1-natives-linux.jar"
        );
        assert!(c.is_native());
        let c = parse_maven("net.fabricmc:fabric-loader:0.16.14").unwrap();
        assert_eq!(
            c.path(),
            "net/fabricmc/fabric-loader/0.16.14/fabric-loader-0.16.14.jar"
        );
        assert!(!c.is_native());
        let c = parse_maven("net.fabricmc:intermediary:1.20.1").unwrap();
        assert_eq!(c.ext, "jar");
        assert!(parse_maven("tul-rovid").is_none());
        assert!(parse_maven("a:b:1/../c").is_none());
        assert!(parse_maven("a:b:c:d:e").is_none());
    }

    #[test]
    fn resolves_libraries_for_linux() {
        let json = r#"{
            "id": "1.20.1",
            "mainClass": "net.minecraft.client.main.Main",
            "libraries": [
                {"name": "com.mojang:brigadier:1.0.18", "downloads": {"artifact": {"path": "com/mojang/brigadier/1.0.18/brigadier-1.0.18.jar", "sha1": "abc", "size": 10, "url": "https://libraries.minecraft.net/com/mojang/brigadier/1.0.18/brigadier-1.0.18.jar"}}},
                {"name": "ca.weblite:java-objc-bridge:1.1", "downloads": {"artifact": {"path": "ca/weblite/x.jar", "url": "https://libraries.minecraft.net/ca/weblite/x.jar"}}, "rules": [{"action": "allow", "os": {"name": "osx"}}]},
                {"name": "org.lwjgl:lwjgl-glfw:3.3.1:natives-linux", "downloads": {"artifact": {"path": "org/lwjgl/lwjgl-glfw/3.3.1/lwjgl-glfw-3.3.1-natives-linux.jar", "url": "https://libraries.minecraft.net/org/lwjgl/x.jar"}}, "rules": [{"action": "allow", "os": {"name": "linux"}}]},
                {"name": "net.fabricmc:fabric-loader:0.16.14", "url": "https://maven.fabricmc.net/"}
            ]
        }"#;
        let v: VersionJson = serde_json::from_str(json).unwrap();
        let libs = resolve_libraries(&v, &Env::linux_x86_64());
        assert_eq!(libs.len(), 3);
        assert_eq!(libs[0].path, "com/mojang/brigadier/1.0.18/brigadier-1.0.18.jar");
        assert_eq!(libs[0].sha1.as_deref(), Some("abc"));
        assert!(!libs[0].native);
        assert!(!libs[0].lwjgl);
        assert_eq!(libs[1].name, "org.lwjgl:lwjgl-glfw:3.3.1:natives-linux");
        assert!(libs[1].native);
        assert!(libs[1].lwjgl);
        assert_eq!(
            libs[2].url,
            "https://maven.fabricmc.net/net/fabricmc/fabric-loader/0.16.14/fabric-loader-0.16.14.jar"
        );
        assert!(libs[2].sha1.is_none());
    }

    #[test]
    fn parses_real_like_version_json() {
        // A valódi manifest szerkezetéből kivágott részlet (1.20.1).
        let json = r#"{
            "id": "1.20.1",
            "type": "release",
            "mainClass": "net.minecraft.client.main.Main",
            "assets": "5",
            "assetIndex": {"id": "5", "sha1": "ef48", "size": 100, "totalSize": 654743154, "url": "https://piston-meta.mojang.com/v1/packages/ef48/5.json"},
            "downloads": {"client": {"sha1": "0c3e", "size": 23028853, "url": "https://piston-data.mojang.com/v1/objects/0c3e/client.jar"}},
            "javaVersion": {"component": "java-runtime-gamma", "majorVersion": 17},
            "libraries": [],
            "arguments": {
                "game": ["--username", "${auth_player_name}"],
                "jvm": [
                    {"rules": [{"action": "allow", "os": {"name": "osx"}}], "value": ["-XstartOnFirstThread"]},
                    {"rules": [{"action": "allow", "os": {"name": "windows"}}], "value": ["-XX:HeapDumpPath=MojangTricksIntelDriversForPerformance_javaw.exe_minecraft.exe.heapdump"]},
                    {"rules": [{"action": "allow", "os": {"arch": "x86"}}], "value": ["-Xss1M"]},
                    "-Djava.library.path=${natives_directory}",
                    "-Dminecraft.launcher.brand=${launcher_name}",
                    "-Dminecraft.launcher.version=${launcher_version}",
                    "-cp",
                    "${classpath}"
                ]
            },
            "logging": {"client": {"argument": "-Dlog4j.configurationFile=${path}", "file": {"id": "client-1.12.xml", "sha1": "bd65", "size": 100, "url": "https://piston-data.mojang.com/v1/objects/bd65/client-1.12.xml"}, "type": "log4j2-xml"}}
        }"#;
        let v: VersionJson = serde_json::from_str(json).unwrap();
        assert_eq!(v.id, "1.20.1");
        assert_eq!(v.main_class, "net.minecraft.client.main.Main");
        assert_eq!(v.java_version.as_ref().unwrap().major_version, 17);
        assert_eq!(v.downloads.as_ref().unwrap().client.as_ref().unwrap().size, Some(23028853));
        assert_eq!(v.asset_index.as_ref().unwrap().id, "5");
        assert_eq!(v.logging.as_ref().unwrap().client.as_ref().unwrap().file.as_ref().unwrap().id.as_deref(), Some("client-1.12.xml"));
        let jvm = collect_arguments(&v.arguments.as_ref().unwrap().jvm, &Env::linux_x86_64());
        assert_eq!(
            jvm,
            vec![
                "-Djava.library.path=${natives_directory}",
                "-Dminecraft.launcher.brand=${launcher_name}",
                "-Dminecraft.launcher.version=${launcher_version}",
                "-cp",
                "${classpath}"
            ]
        );
        validate_version_json(&v).unwrap();
    }
}
