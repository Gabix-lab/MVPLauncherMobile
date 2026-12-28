//! Beállítások. A JSON camelCase kulcsokkal íródik (a mobile felület ezt várja),
//! olvasáskor a desktop launcher PascalCase kulcsait (`SelectedGameVersion`,
//! `AutoJoinServerEnabled`, …) is elfogadjuk, így egy desktop `settings.json`
//! közvetlenül betölthető.

use crate::error::Result;
use crate::paths::{normalize_version, DEFAULT_VERSION};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::Path;

pub const MIN_RAM_MB: i32 = 512;
pub const MAX_RAM_MB: i32 = 16384;
/// 32 bites ABI-n (armeabi-v7a, x86) a JVM címtartománya nem bír el 1024 MB
/// heapet ("Could not reserve enough space for ... object heap"), ezért ott
/// ennek a felső korlátnak kell érvényesülnie.
pub const MAX_RAM_MB_32BIT: i32 = 768;

fn default_profiles() -> Vec<Profile> {
    vec![Profile::default()]
}

fn default_selected_profile() -> String {
    "Player".to_string()
}

fn default_ram() -> i32 {
    4096
}

fn default_language() -> String {
    "hu".to_string()
}

fn default_version() -> String {
    DEFAULT_VERSION.to_string()
}

fn default_theme() -> String {
    "System".to_string()
}

fn default_java_preset() -> String {
    "Default".to_string()
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Profile {
    #[serde(alias = "Name")]
    pub name: String,
    #[serde(rename = "type", alias = "Type")]
    pub kind: String,
    #[serde(alias = "Uuid")]
    pub uuid: String,
    /// Microsoft-fiókhoz tartozó Minecraft access token (MSA -> XBL -> XSTS -> MC).
    #[serde(alias = "AccessToken")]
    pub access_token: String,
    /// Microsoft refresh token (a lejárt access token megújításához).
    #[serde(alias = "RefreshToken")]
    pub refresh_token: String,
    /// Xbox felhasználóazonosító (`xid`) a `--xuid` játékargumentumhoz.
    #[serde(alias = "Xuid")]
    pub xuid: String,
    /// A Minecraft access token lejárata Unix másodpercben.
    #[serde(alias = "ExpiresAt")]
    pub expires_at: i64,
}

impl Default for Profile {
    fn default() -> Self {
        Self {
            name: "Player".to_string(),
            kind: "Offline".to_string(),
            uuid: String::new(),
            access_token: String::new(),
            refresh_token: String::new(),
            xuid: String::new(),
            expires_at: 0,
        }
    }
}

impl Profile {
    /// Igaz, ha a profil Microsoft-fiókhoz tartozik (nem offline).
    pub fn is_microsoft(&self) -> bool {
        self.kind.eq_ignore_ascii_case("Microsoft")
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", default)]
pub struct Settings {
    #[serde(alias = "Profiles")]
    pub profiles: Vec<Profile>,
    #[serde(alias = "SelectedProfile")]
    pub selected_profile: String,
    #[serde(alias = "RamMb")]
    pub ram_mb: i32,
    #[serde(alias = "Language")]
    pub language: String,
    #[serde(
        alias = "SelectedGameVersion",
        alias = "selectedGameVersion",
        alias = "SelectedVersion"
    )]
    pub selected_version: String,
    #[serde(alias = "AutoJoinServerEnabled", alias = "autoJoinServerEnabled")]
    pub auto_join_enabled: bool,
    #[serde(alias = "AutoJoinServerAddress", alias = "autoJoinServerAddress")]
    pub auto_join_address: String,
    #[serde(alias = "Theme")]
    pub theme: String,
    #[serde(alias = "JavaPreset")]
    pub java_preset: String,
    #[serde(alias = "JavaArgs")]
    pub java_args: String,
    /// Automatikus launcher-frissítés ellenőrzése indításkor (a desktop
    /// launcherhez hasonlóan). Alapból be van kapcsolva.
    #[serde(alias = "AutoUpdate", alias = "AutoUpdateEnabled", alias = "autoUpdateEnabled")]
    pub auto_update: bool,
}

impl Default for Settings {
    fn default() -> Self {
        Self {
            profiles: default_profiles(),
            selected_profile: default_selected_profile(),
            ram_mb: default_ram(),
            language: default_language(),
            selected_version: default_version(),
            auto_join_enabled: false,
            auto_join_address: String::new(),
            theme: default_theme(),
            java_preset: default_java_preset(),
            java_args: String::new(),
            auto_update: true,
        }
    }
}

impl Settings {
    /// Ugyanaz a tisztítás, amit a desktop `AppSettings.Normalize()` végez,
    /// a mobilra érvényes RAM korlátokkal.
    pub fn normalize(&mut self) {
        self.profiles
            .retain(|p| !p.name.trim().is_empty());
        for p in &mut self.profiles {
            p.name = p.name.trim().to_string();
            if p.kind.trim().is_empty() {
                p.kind = "Offline".to_string();
            }
        }
        if self.profiles.is_empty() {
            self.profiles = default_profiles();
            self.selected_profile = default_selected_profile();
        }
        if !self
            .profiles
            .iter()
            .any(|p| p.name == self.selected_profile)
        {
            self.selected_profile = self.profiles[0].name.clone();
        }
        if self.language.trim().is_empty() {
            self.language = "hu".to_string();
        }
        if self.java_preset.trim().is_empty() {
            self.java_preset = default_java_preset();
        }
        if self.theme.is_empty() {
            self.theme = default_theme();
        }
        self.ram_mb = self.ram_mb.clamp(MIN_RAM_MB, MAX_RAM_MB);
        self.selected_version = normalize_version(&self.selected_version);
        self.auto_join_address = self.auto_join_address.trim().to_string();
    }

    /// Betöltés a megadott fájlból; hiányzó vagy sérült fájl esetén az
    /// alapértelmezett beállításokkal tér vissza.
    pub fn load(path: &Path) -> Settings {
        match fs::read_to_string(path) {
            Ok(text) => match serde_json::from_str::<Settings>(&text) {
                Ok(mut s) => {
                    s.normalize();
                    s
                }
                Err(_) => Settings::default(),
            },
            Err(_) => Settings::default(),
        }
    }

    /// Mentés atomikusan (előbb `.tmp`, utána átnevezés).
    pub fn save(&self, path: &Path) -> Result<()> {
        let mut clean = self.clone();
        clean.normalize();
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        let json = serde_json::to_string_pretty(&clean)?;
        let tmp = path.with_extension("json.tmp");
        fs::write(&tmp, json)?;
        if path.exists() {
            // Windows-on a rename nem ír felül létező fájlt.
            let _ = fs::remove_file(path);
        }
        fs::rename(&tmp, path)?;
        Ok(())
    }

    /// Az aktív profil neve és a hozzá tartozó offline UUID.
    pub fn active_profile(&self) -> Profile {
        self.profiles
            .iter()
            .find(|p| p.name == self.selected_profile)
            .cloned()
            .unwrap_or_else(|| Profile {
                name: if self.selected_profile.trim().is_empty() {
                    "Player".to_string()
                } else {
                    self.selected_profile.clone()
                },
                kind: "Offline".to_string(),
                ..Profile::default()
            })
    }

    /// Új (vagy meglévő) offline profil beállítása aktívként.
    pub fn set_offline_profile(&mut self, name: &str) {
        let name = name.trim();
        let name = if name.is_empty() { "Player" } else { name };
        if !self.profiles.iter().any(|p| p.name == name) {
            self.profiles.push(Profile {
                name: name.to_string(),
                kind: "Offline".to_string(),
                ..Profile::default()
            });
        }
        self.selected_profile = name.to_string();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn defaults_are_sane() {
        let s = Settings::default();
        assert_eq!(s.ram_mb, 4096);
        assert_eq!(s.language, "hu");
        assert_eq!(s.selected_version, "1.19.4");
        assert_eq!(s.selected_profile, "Player");
        assert_eq!(s.profiles.len(), 1);
    }

    #[test]
    fn reads_camel_case_and_pascal_case() {
        let camel = r#"{
            "profiles": [{"name": "Gabix", "type": "Offline", "uuid": ""}],
            "selectedProfile": "Gabix",
            "ramMb": 3072,
            "language": "hu",
            "selectedVersion": "1.20.1",
            "autoJoinEnabled": true,
            "autoJoinAddress": "example.org:25565"
        }"#;
        let mut s: Settings = serde_json::from_str(camel).unwrap();
        s.normalize();
        assert_eq!(s.selected_profile, "Gabix");
        assert_eq!(s.ram_mb, 3072);
        assert_eq!(s.selected_version, "1.20.1");
        assert!(s.auto_join_enabled);
        assert_eq!(s.auto_join_address, "example.org:25565");

        // A desktop által írt (PascalCase) fájl is betölthető.
        let pascal = r#"{
            "Profiles": [{"Name": "Gabix", "Type": "Offline", "Uuid": ""}],
            "SelectedProfile": "Gabix",
            "RamMb": 4096,
            "Theme": "System",
            "LauncherBehavior": "Close",
            "Language": "hu",
            "JavaPreset": "Default",
            "JavaArgs": "",
            "SelectedGameVersion": "1.20",
            "AutoJoinServerEnabled": true,
            "AutoJoinServerAddress": "localhost"
        }"#;
        let mut s2: Settings = serde_json::from_str(pascal).unwrap();
        s2.normalize();
        assert_eq!(s2.selected_profile, "Gabix");
        assert_eq!(s2.selected_version, "1.20");
        assert!(s2.auto_join_enabled);
        assert_eq!(s2.auto_join_address, "localhost");
    }

    #[test]
    fn serializes_camel_case() {
        let mut s = Settings::default();
        s.selected_version = "1.20.1".into();
        let v = serde_json::to_value(&s).unwrap();
        assert!(v.get("selectedVersion").is_some());
        assert!(v.get("selectedGameVersion").is_none());
        assert_eq!(v["autoJoinEnabled"], false);
        assert_eq!(v["autoUpdate"], true);
        assert_eq!(v["ramMb"], 4096);
    }

    #[test]
    fn microsoft_profile_round_trips_camel_case() {
        let mut s = Settings::default();
        s.profiles = vec![Profile {
            name: "Steve".into(),
            kind: "Microsoft".into(),
            uuid: "069a79f4-44e9-4726-a5be-fca90e38aaf5".into(),
            access_token: "mc-token".into(),
            refresh_token: "msa-refresh".into(),
            xuid: "2535435674044577".into(),
            expires_at: 1_800_000_000,
        }];
        s.selected_profile = "Steve".into();
        let v = serde_json::to_value(&s).unwrap();
        assert_eq!(v["profiles"][0]["type"], "Microsoft");
        assert_eq!(v["profiles"][0]["accessToken"], "mc-token");
        assert_eq!(v["profiles"][0]["refreshToken"], "msa-refresh");
        assert_eq!(v["profiles"][0]["expiresAt"], 1_800_000_000u64);
        let back: Settings = serde_json::from_value(v).unwrap();
        assert!(back.active_profile().is_microsoft());
        assert_eq!(back.active_profile().xuid, "2535435674044577");
        // A régi (Microsoft mezők nélküli) offline fájl is betölthető.
        let legacy: Settings = serde_json::from_str(r#"{"profiles":[{"name":"Gabix","type":"Offline","uuid":""}],"selectedProfile":"Gabix"}"#).unwrap();
        assert!(!legacy.active_profile().is_microsoft());
        assert_eq!(legacy.active_profile().expires_at, 0);
    }

    #[test]
    fn normalizes_bad_values() {
        let mut s = Settings {
            profiles: vec![Profile {
                name: "  ".into(),
                kind: String::new(),
                ..Profile::default()
            }],
            selected_profile: "Senki".into(),
            ram_mb: 99999,
            language: String::new(),
            selected_version: "1.99".into(),
            auto_join_enabled: false,
            auto_join_address: "  play.example.org  ".into(),
            theme: String::new(),
            java_preset: String::new(),
            java_args: String::new(),
            auto_update: false,
        };
        s.normalize();
        assert_eq!(s.profiles.len(), 1);
        assert_eq!(s.selected_profile, "Player");
        assert_eq!(s.ram_mb, MAX_RAM_MB);
        assert_eq!(s.language, "hu");
        assert_eq!(s.selected_version, DEFAULT_VERSION);
        assert_eq!(s.auto_join_address, "play.example.org");
    }

    #[test]
    fn round_trips_through_disk() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("settings.json");
        let mut s = Settings::default();
        s.set_offline_profile("Gabix");
        s.ram_mb = 2048;
        s.selected_version = "1.20.1".into();
        s.auto_join_enabled = true;
        s.auto_join_address = "play.example.org".into();
        s.save(&path).unwrap();

        let loaded = Settings::load(&path);
        assert_eq!(loaded, s);
        assert_eq!(loaded.active_profile().name, "Gabix");
    }

    #[test]
    fn corrupted_file_falls_back_to_defaults() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("settings.json");
        fs::write(&path, "{ nem json").unwrap();
        let loaded = Settings::load(&path);
        assert_eq!(loaded, Settings::default());
    }

    #[test]
    fn auto_update_defaults_true_and_round_trips() {
        // Régi settings.json (autoUpdate mező nélkül) betöltésekor be van kapcsolva.
        let legacy: Settings = serde_json::from_str(r#"{"ramMb":2048}"#).unwrap();
        assert!(legacy.auto_update);
        let mut s = Settings::default();
        s.auto_update = false;
        let v = serde_json::to_value(&s).unwrap();
        assert_eq!(v["autoUpdate"], false);
        let back: Settings = serde_json::from_value(v).unwrap();
        assert!(!back.auto_update);
    }
}
