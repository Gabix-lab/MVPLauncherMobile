//! Fabric meta: loader verzió választás és profil JSON lekérése
//! (`https://meta.fabricmc.net/v2`).

use crate::error::{Error, Result};
use crate::version::VersionJson;
use serde::Deserialize;

pub const FABRIC_META_BASE: &str = "https://meta.fabricmc.net/v2";

#[derive(Debug, Clone, Deserialize)]
pub struct LoaderEntry {
    pub loader: LoaderInfo,
}

#[derive(Debug, Clone, Deserialize)]
pub struct LoaderInfo {
    pub version: String,
    #[serde(default)]
    pub stable: bool,
}

/// Az adott MC verzióhoz elérhető Fabric loader verziók listája.
pub fn fetch_loaders(agent: &ureq::Agent, game_version: &str) -> Result<Vec<LoaderEntry>> {
    let url = format!("{FABRIC_META_BASE}/versions/loader/{game_version}");
    let value = crate::net::get_json(agent, &url)?;
    let list: Vec<LoaderEntry> = serde_json::from_value(value)?;
    Ok(list)
}

/// Az első stabil loader verzió (ha nincs stabil, az első találat).
pub fn pick_loader(loaders: &[LoaderEntry]) -> Option<String> {
    loaders
        .iter()
        .find(|l| l.loader.stable)
        .or_else(|| loaders.first())
        .map(|l| l.loader.version.clone())
}

/// A legfrissebb stabil Fabric loader verzió az adott MC verzióhoz.
pub fn latest_loader_version(agent: &ureq::Agent, game_version: &str) -> Result<String> {
    let loaders = fetch_loaders(agent, game_version)?;
    pick_loader(&loaders)
        .ok_or_else(|| Error::invalid(format!("nincs Fabric loader a {game_version} verzióhoz")))
}

/// Fabric profil JSON (teljes verzió JSON `inheritsFrom`-mal és a Fabric
/// könyvtárakkal).
pub fn fetch_profile(
    agent: &ureq::Agent,
    game_version: &str,
    loader_version: &str,
) -> Result<VersionJson> {
    let url = format!("{FABRIC_META_BASE}/versions/loader/{game_version}/{loader_version}/profile/json");
    let value = crate::net::get_json(agent, &url)?;
    let profile: VersionJson = serde_json::from_value(value)?;
    Ok(profile)
}

/// A Fabric verzió azonosítója a sablon szerint (`fabric-loader-<loader>-<mc>`),
/// visszaesésként a profil saját `id` mezője.
pub fn profile_id(game_version: &str, loader_version: &str, profile: &VersionJson) -> String {
    if !profile.id.trim().is_empty() {
        return profile.id.clone();
    }
    format!("fabric-loader-{loader_version}-{game_version}")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn picks_first_stable_or_first() {
        let list: Vec<LoaderEntry> = serde_json::from_str(
            r#"[
                {"loader": {"version": "0.20.2-beta", "stable": false}},
                {"loader": {"version": "0.20.1", "stable": true}},
                {"loader": {"version": "0.20.0", "stable": false}}
            ]"#,
        )
        .unwrap();
        assert_eq!(pick_loader(&list).as_deref(), Some("0.20.1"));

        let only_beta: Vec<LoaderEntry> =
            serde_json::from_str(r#"[{"loader": {"version": "0.21.0-beta", "stable": false}}]"#)
                .unwrap();
        assert_eq!(pick_loader(&only_beta).as_deref(), Some("0.21.0-beta"));
        assert!(pick_loader(&[]).is_none());
    }

    #[test]
    fn profile_id_falls_back_to_template() {
        let mut profile = VersionJson::default();
        assert_eq!(
            profile_id("1.19.4", "0.16.14", &profile),
            "fabric-loader-0.16.14-1.19.4"
        );
        profile.id = "fabric-loader-0.16.14-1.19.4".into();
        assert_eq!(profile_id("1.19.4", "0.16.14", &profile), "fabric-loader-0.16.14-1.19.4");
    }

    #[test]
    fn parses_fabric_profile_shape() {
        // A valódi meta válasz szerkezete (1.20.1, 0.20.1).
        let json = r#"{
            "id": "fabric-loader-0.20.1-1.20.1",
            "inheritsFrom": "1.20.1",
            "releaseTime": "2026-01-01T00:00:00+00:00",
            "time": "2026-01-01T00:00:00+00:00",
            "type": "release",
            "mainClass": "net.fabricmc.loader.impl.launch.knot.KnotClient",
            "arguments": {
                "game": [],
                "jvm": ["-XX:+UnlockDiagnosticVMOptions", "-XX:-UseBASE64Intrinsics", "-DFabricMcEmu= net.minecraft.client.main.Main "]
            },
            "libraries": [
                {"name": "org.ow2.asm:asm:9.10.1", "url": "https://maven.fabricmc.net/"},
                {"name": "net.fabricmc:sponge-mixin:0.17.5+mixin.0.8.7", "url": "https://maven.fabricmc.net/"},
                {"name": "net.fabricmc:intermediary:1.20.1", "url": "https://maven.fabricmc.net/"},
                {"name": "net.fabricmc:fabric-loader:0.20.1", "url": "https://maven.fabricmc.net/"}
            ]
        }"#;
        let p: VersionJson = serde_json::from_str(json).unwrap();
        assert_eq!(p.inherits_from.as_deref(), Some("1.20.1"));
        assert_eq!(p.main_class, "net.fabricmc.loader.impl.launch.knot.KnotClient");
        assert_eq!(p.libraries.len(), 4);
        let libs = crate::version::resolve_libraries(&p, &crate::version::Env::linux_x86_64());
        assert_eq!(libs.len(), 4);
        assert_eq!(
            libs[1].url,
            "https://maven.fabricmc.net/net/fabricmc/sponge-mixin/0.17.5+mixin.0.8.7/sponge-mixin-0.17.5+mixin.0.8.7.jar"
        );
    }
}
