//! Modrinth API v2: mod keresés Fabric + MC verzió szűréssel, és a legfrissebb
//! kompatibilis fájl letöltése a mods könyvtárba.

use crate::error::{Error, Result};
use crate::event::Reporter;
use crate::mods::{find_mod, install_mod_bytes, is_safe_mod_file, ModEntry};
use crate::paths::Paths;
use serde::{Deserialize, Serialize};

pub const MODRINTH_API: &str = "https://api.modrinth.com/v2";

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ModrinthHit {
    pub project_id: String,
    pub slug: String,
    pub title: String,
    pub description: String,
    pub author: String,
    pub downloads: u64,
    pub icon_url: Option<String>,
    pub categories: Vec<String>,
}

#[derive(Debug, Clone, Deserialize)]
struct SearchResponse {
    #[serde(default)]
    hits: Vec<SearchHitRaw>,
}

#[derive(Debug, Clone, Deserialize)]
struct SearchHitRaw {
    project_id: String,
    #[serde(default)]
    slug: String,
    #[serde(default)]
    title: String,
    #[serde(default)]
    description: String,
    #[serde(default)]
    author: String,
    #[serde(default)]
    downloads: u64,
    #[serde(default)]
    icon_url: Option<String>,
    #[serde(default)]
    categories: Vec<String>,
}

#[derive(Debug, Clone, Deserialize)]
struct VersionRaw {
    #[serde(default)]
    files: Vec<VersionFileRaw>,
}

#[derive(Debug, Clone, Deserialize)]
struct VersionFileRaw {
    #[serde(default)]
    url: String,
    #[serde(default)]
    filename: String,
    #[serde(default)]
    primary: bool,
    #[serde(default)]
    size: u64,
    #[serde(default)]
    hashes: FileHashes,
}

#[derive(Debug, Clone, Default, Deserialize)]
struct FileHashes {
    #[serde(default)]
    sha1: Option<String>,
}

/// A Fabric + adott MC verzió facet szűrő URL-kódolt alakja.
pub fn facets(version: &str) -> String {
    let raw = format!(
        r#"[["project_type:mod"],["categories:fabric"],["versions:{version}"]]"#
    );
    urlencoding::encode(&raw).into_owned()
}

pub fn search_url(query: &str, version: &str, limit: usize) -> String {
    let index = if query.trim().is_empty() {
        "downloads"
    } else {
        "relevance"
    };
    format!(
        "{MODRINTH_API}/search?query={}&facets={}&index={index}&limit={}",
        urlencoding::encode(query.trim()),
        facets(version),
        limit.clamp(1, 50)
    )
}

/// Mod keresése a Modrinth-en (csak kliensoldali modok, Fabric, adott MC verzió).
pub fn search(
    agent: &ureq::Agent,
    query: &str,
    version: &str,
    limit: usize,
) -> Result<Vec<ModrinthHit>> {
    let url = search_url(query, version, limit.clamp(1, 50));
    let value = crate::net::get_json(agent, &url)?;
    let response: SearchResponse = serde_json::from_value(value)?;
    Ok(response
        .hits
        .into_iter()
        .map(|h| ModrinthHit {
            project_id: h.project_id,
            slug: h.slug,
            title: h.title,
            description: h.description,
            author: h.author,
            downloads: h.downloads,
            icon_url: h.icon_url.filter(|u| !u.is_empty()),
            categories: h.categories,
        })
        .collect())
}

pub fn versions_url(project_id: &str, version: &str) -> String {
    let loaders = urlencoding::encode(r#"["fabric"]"#);
    let game_versions_raw = format!(r#"["{version}"]"#);
    let game_versions = urlencoding::encode(&game_versions_raw);
    format!(
        "{MODRINTH_API}/project/{}/version?loaders={loaders}&game_versions={game_versions}",
        urlencoding::encode(project_id.trim())
    )
}

/// A projekt Fabric + MC verzió kompatibilis verziói (a Modrinth a
/// legfrissebbet adja vissza elöl).
pub fn fetch_versions(
    agent: &ureq::Agent,
    project_id: &str,
    version: &str,
) -> Result<Vec<(String, String, Option<String>, u64)>> {
    // (fájlnév, url, sha1, méret)
    let url = versions_url(project_id, version);
    let value = crate::net::get_json(agent, &url)?;
    let versions: Vec<VersionRaw> = serde_json::from_value(value)?;
    let mut out = Vec::new();
    for v in versions {
        let picked = v
            .files
            .iter()
            .find(|f| f.primary && !f.url.is_empty())
            .or_else(|| v.files.iter().find(|f| !f.url.is_empty()));
        if let Some(f) = picked {
            let filename = if f.filename.is_empty() {
                f.url
                    .rsplit('/')
                    .next()
                    .unwrap_or("")
                    .to_string()
            } else {
                f.filename.clone()
            };
            out.push((
                filename,
                f.url.clone(),
                f.hashes.sha1.clone().filter(|s| !s.is_empty()),
                f.size,
            ));
        }
    }
    Ok(out)
}

/// A projekt legfrissebb Fabric + MC verzió kompatibilis fájljának letöltése
/// a `mods/` könyvtárba.
pub fn install(
    agent: &ureq::Agent,
    paths: &Paths,
    version: &str,
    project_id: &str,
    reporter: &mut Reporter<'_>,
) -> Result<ModEntry> {
    let candidates = fetch_versions(agent, project_id, version)?;
    let (filename, url, sha1, size) = candidates
        .into_iter()
        .next()
        .ok_or_else(|| Error::other("nincs ehhez a verzióhoz kompatibilis Modrinth fájl"))?;
    if !is_safe_mod_file(&filename) {
        return Err(Error::invalid(format!(
            "a Modrinth fájlnév nem biztonságos: {filename}"
        )));
    }
    reporter.log(format!("Mod letöltése: {filename}"));
    let bytes = crate::net::get_bytes(agent, &url)?;
    if let Some(expected) = sha1.as_deref() {
        let actual = crate::net::sha1_bytes(&bytes);
        if !actual.eq_ignore_ascii_case(expected) {
            return Err(Error::http(format!(
                "{filename}: SHA-1 eltérés (várt {expected}, kapott {actual})"
            )));
        }
    }
    if size > 0 && bytes.len() as u64 != size {
        return Err(Error::http(format!(
            "{filename}: méret eltérés (várt {size}, kapott {})",
            bytes.len()
        )));
    }
    let dest = install_mod_bytes(paths, version, &filename, &bytes)?;
    reporter.log(format!("Mod telepítve: {}", dest.display()));
    find_mod(paths, version, &filename)
        .ok_or_else(|| Error::other("a telepített mod nem található a listában"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn builds_search_urls() {
        let url = search_url("sodium", "1.19.4", 20);
        assert!(url.starts_with("https://api.modrinth.com/v2/search?query=sodium&facets="));
        assert!(url.contains("project_type%3Amod"));
        assert!(url.contains("categories%3Afabric"));
        assert!(url.contains("versions%3A1.19.4"));
        assert!(url.contains("index=relevance"));
        assert!(url.contains("limit=20"));

        let empty = search_url("   ", "1.20.1", 100);
        assert!(empty.contains("query=&"));
        assert!(empty.contains("index=downloads"));
        assert!(empty.contains("limit=50"));
    }

    #[test]
    fn builds_versions_url() {
        let url = versions_url("AANobbMI", "1.20.1");
        assert_eq!(
            url,
            "https://api.modrinth.com/v2/project/AANobbMI/version?loaders=%5B%22fabric%22%5D&game_versions=%5B%221.20.1%22%5D"
        );
    }

    #[test]
    fn parses_search_response() {
        let json = r#"{
            "hits": [
                {
                    "project_id": "AANobbMI", "project_type": "mod", "slug": "sodium",
                    "author": "jellysquid3", "title": "Sodium", "description": "Lejátszásra optimalizált…",
                    "categories": ["optimization", "fabric"], "display_categories": ["optimization"],
                    "versions": ["1.19.4", "1.20.1"], "downloads": 268415672, "follows": 12345,
                    "icon_url": "https://cdn.modrinth.com/data/AANobbMI/icon.webp",
                    "date_created": "2020-10-01T00:00:00Z", "date_modified": "2026-01-01T00:00:00Z",
                    "latest_version": "abc", "license": "LGPL-3.0-only", "client_side": "required",
                    "server_side": "optional", "gallery": []
                }
            ],
            "offset": 0, "limit": 20, "total_hits": 47
        }"#;
        let resp: SearchResponse = serde_json::from_str(json).unwrap();
        assert_eq!(resp.hits.len(), 1);
        let h = &resp.hits[0];
        assert_eq!(h.project_id, "AANobbMI");
        assert_eq!(h.title, "Sodium");
        assert_eq!(h.downloads, 268415672);
        assert_eq!(h.icon_url.as_deref(), Some("https://cdn.modrinth.com/data/AANobbMI/icon.webp"));
        let hit = ModrinthHit {
            project_id: h.project_id.clone(),
            slug: h.slug.clone(),
            title: h.title.clone(),
            description: h.description.clone(),
            author: h.author.clone(),
            downloads: h.downloads,
            icon_url: h.icon_url.clone(),
            categories: h.categories.clone(),
        };
        let v = serde_json::to_value(&hit).unwrap();
        assert_eq!(v["projectId"], "AANobbMI");
        assert_eq!(v["iconUrl"], "https://cdn.modrinth.com/data/AANobbMI/icon.webp");
    }

    #[test]
    fn parses_version_response() {
        let json = r#"[
            {
                "game_versions": ["1.20.1"], "loaders": ["fabric"], "id": "OihdIimA",
                "project_id": "AANobbMI", "featured": true, "name": "Sodium 0.5.13 for Fabric",
                "version_number": "mc1.20.1-0.5.13-fabric", "version_type": "release",
                "files": [
                    {"url": "https://cdn.modrinth.com/data/AANobbMI/versions/OihdIimA/sodium-fabric-0.5.13%2Bmc1.20.1.jar",
                     "filename": "sodium-fabric-0.5.13+mc1.20.1.jar", "primary": true, "size": 971552,
                     "hashes": {"sha1": "aaaa", "sha512": "bbbb"}},
                    {"url": "https://cdn.modrinth.com/data/AANobbMI/versions/OihdIimA/sources.jar",
                     "filename": "sources.jar", "primary": false, "size": 100, "hashes": {}}
                ],
                "dependencies": []
            }
        ]"#;
        let versions: Vec<VersionRaw> = serde_json::from_str(json).unwrap();
        assert_eq!(versions.len(), 1);
        let files = &versions[0].files;
        let primary = files.iter().find(|f| f.primary).unwrap();
        assert_eq!(primary.filename, "sodium-fabric-0.5.13+mc1.20.1.jar");
        assert_eq!(primary.hashes.sha1.as_deref(), Some("aaaa"));
        assert_eq!(primary.size, 971552);
        assert!(is_safe_mod_file(&primary.filename));
    }
}
