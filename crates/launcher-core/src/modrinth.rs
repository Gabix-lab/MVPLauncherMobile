//! Modrinth API v2: mod keresés Fabric + MC verzió szűréssel, és a legfrissebb
//! kompatibilis fájl letöltése a mods könyvtárba. Telepítéskor a required
//! függőségek automatikusan, rekurzívan települnek, és a kiválasztott MC
//! verzióhoz legjobban illeszkedő build kerül előnyben.

use crate::error::{Error, Result};
use crate::event::Reporter;
use crate::mods::{find_mod, install_mod_bytes, is_safe_mod_file, ModEntry};
use crate::paths::Paths;
use serde::{Deserialize, Serialize};

pub const MODRINTH_API: &str = "https://api.modrinth.com/v2";

/// A függőségi lánc mélységének felső korlátja (véd a végtelen rekurzió ellen).
const MAX_DEPENDENCY_DEPTH: usize = 8;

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
    id: String,
    #[serde(default)]
    project_id: String,
    #[serde(default)]
    version_number: String,
    #[serde(default)]
    game_versions: Vec<String>,
    #[serde(default)]
    files: Vec<VersionFileRaw>,
    #[serde(default)]
    dependencies: Vec<DependencyRaw>,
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

#[derive(Debug, Clone, Default, Deserialize)]
struct DependencyRaw {
    #[serde(default)]
    version_id: Option<String>,
    #[serde(default)]
    project_id: Option<String>,
    #[serde(default)]
    dependency_type: String,
}

/// Egy Modrinth verzió jelöltje a telepítéshez.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Candidate {
    pub id: String,
    pub project_id: String,
    pub version_number: String,
    pub game_versions: Vec<String>,
    pub filename: String,
    pub url: String,
    pub sha1: Option<String>,
    pub size: u64,
    pub dependencies: Vec<Dependency>,
}

/// Egy Modrinth függőségi bejegyzés.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Dependency {
    pub version_id: Option<String>,
    pub project_id: Option<String>,
    pub dependency_type: String,
}

fn clean(s: Option<String>) -> Option<String> {
    s.filter(|v| !v.is_empty())
}

fn candidate_from_raw(v: VersionRaw) -> Option<Candidate> {
    let picked = v
        .files
        .iter()
        .find(|f| f.primary && !f.url.is_empty())
        .or_else(|| v.files.iter().find(|f| !f.url.is_empty()))?;
    let filename = if picked.filename.is_empty() {
        picked.url.rsplit('/').next().unwrap_or("").to_string()
    } else {
        picked.filename.clone()
    };
    Some(Candidate {
        id: v.id,
        project_id: v.project_id,
        version_number: v.version_number,
        game_versions: v.game_versions,
        filename,
        url: picked.url.clone(),
        sha1: clean(picked.hashes.sha1.clone()),
        size: picked.size,
        dependencies: v
            .dependencies
            .into_iter()
            .map(|d| Dependency {
                version_id: clean(d.version_id),
                project_id: clean(d.project_id),
                dependency_type: d.dependency_type,
            })
            .collect(),
    })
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

pub fn version_url(version_id: &str) -> String {
    format!(
        "{MODRINTH_API}/version/{}",
        urlencoding::encode(version_id.trim())
    )
}

/// A projekt Fabric + MC verzió kompatibilis verzióinak jelöltjei
/// (a Modrinth a legfrissebbet adja vissza elöl).
pub fn fetch_candidates(
    agent: &ureq::Agent,
    project_id: &str,
    version: &str,
) -> Result<Vec<Candidate>> {
    let url = versions_url(project_id, version);
    let value = crate::net::get_json(agent, &url)?;
    let raw: Vec<VersionRaw> = serde_json::from_value(value)?;
    Ok(raw.into_iter().filter_map(candidate_from_raw).collect())
}

/// Egy konkrét Modrinth verzió azonosító lekérése (`/version/{id}`).
pub fn fetch_version(agent: &ureq::Agent, version_id: &str) -> Result<Candidate> {
    let url = version_url(version_id);
    let value = crate::net::get_json(agent, &url)?;
    let raw: VersionRaw = serde_json::from_value(value)?;
    candidate_from_raw(raw).ok_or_else(|| Error::other("a Modrinth verzióhoz nincs letölthető fájl"))
}

/// A projekt Fabric + MC verzió kompatibilis verziói (a Modrinth a
/// legfrissebbet adja vissza elöl).
/// Visszatérés: (fájlnév, url, sha1, méret).
pub fn fetch_versions(
    agent: &ureq::Agent,
    project_id: &str,
    version: &str,
) -> Result<Vec<(String, String, Option<String>, u64)>> {
    Ok(fetch_candidates(agent, project_id, version)?
        .into_iter()
        .map(|c| (c.filename, c.url, c.sha1, c.size))
        .collect())
}

/// Igaz, ha a `version` token önállóan szerepel a szövegben: előtte/utána
/// nem számjegy áll, és nem egy hosszabb verziószám része (pl. az "1.20"
/// nem egyezik a "1.20.1"-gyel, az "1.19.4" viszont igen a
/// `mod-1.19.4-build.jar`-ban, de nem a `mod-1.19.40.jar`-ban).
pub fn contains_version_token(haystack: &str, version: &str) -> bool {
    if version.is_empty() || haystack.is_empty() {
        return false;
    }
    let mut from = 0;
    while let Some(pos) = haystack[from..].find(version) {
        let start = from + pos;
        let end = start + version.len();
        let before = haystack[..start].chars().next_back();
        let before_ok = match before {
            None => true,
            Some(c) if c.is_ascii_digit() => false,
            Some('.') => !haystack[..start]
                .chars()
                .rev()
                .nth(1)
                .map(|p| p.is_ascii_digit())
                .unwrap_or(false),
            Some(_) => true,
        };
        let after = haystack[end..].chars().next();
        let after_ok = match after {
            None => true,
            Some(c) if c.is_ascii_digit() => false,
            Some('.') => !haystack[end..]
                .chars()
                .nth(1)
                .map(|n| n.is_ascii_digit())
                .unwrap_or(false),
            Some(_) => true,
        };
        if before_ok && after_ok {
            return true;
        }
        from = start + 1;
    }
    false
}

/// A legjobban illeszkedő verzió kiválasztása a kiválasztott MC verzióhoz:
/// 1. a fájlnévben/verziószámban a MC verzió szerepel, és csak ezt támogatja,
/// 2. a fájlnévben/verziószámban a MC verzió szerepel,
/// 3. csak ezt az MC verziót támogatja (a fájlneve nem mond ellent),
/// 4. egyébként az első (legfrissebb) jelölt.
pub fn select_candidate<'a>(candidates: &'a [Candidate], mc_version: &str) -> Option<&'a Candidate> {
    if candidates.is_empty() {
        return None;
    }
    let exact = |c: &Candidate| {
        !c.game_versions.is_empty() && c.game_versions.iter().all(|g| g == mc_version)
    };
    let named = |c: &Candidate| {
        contains_version_token(&c.filename, mc_version)
            || contains_version_token(&c.version_number, mc_version)
    };
    candidates
        .iter()
        .find(|c| named(c) && exact(c))
        .or_else(|| candidates.iter().find(|c| named(c)))
        .or_else(|| candidates.iter().find(|c| exact(c)))
        .or_else(|| candidates.first())
}

fn install_candidate(
    agent: &ureq::Agent,
    paths: &Paths,
    version: &str,
    candidate: &Candidate,
    reporter: &mut Reporter<'_>,
    skip_if_exists: bool,
) -> Result<ModEntry> {
    let filename = &candidate.filename;
    if !is_safe_mod_file(filename) {
        return Err(Error::invalid(format!(
            "a Modrinth fájlnév nem biztonságos: {filename}"
        )));
    }
    if skip_if_exists {
        if let Some(existing) = find_mod(paths, version, filename) {
            reporter.log(format!("Már telepítve: {filename}"));
            return Ok(existing);
        }
    }
    reporter.log(format!("Mod letöltése: {filename}"));
    let bytes = crate::net::get_bytes(agent, &candidate.url)?;
    if let Some(expected) = candidate.sha1.as_deref() {
        let actual = crate::net::sha1_bytes(&bytes);
        if !actual.eq_ignore_ascii_case(expected) {
            return Err(Error::http(format!(
                "{filename}: SHA-1 eltérés (várt {expected}, kapott {actual})"
            )));
        }
    }
    if candidate.size > 0 && bytes.len() as u64 != candidate.size {
        return Err(Error::http(format!(
            "{filename}: méret eltérés (várt {}, kapott {})",
            candidate.size,
            bytes.len()
        )));
    }
    let dest = install_mod_bytes(paths, version, filename, &bytes)?;
    reporter.log(format!("Mod telepítve: {}", dest.display()));
    find_mod(paths, version, filename)
        .ok_or_else(|| Error::other("a telepített mod nem található a listában"))
}

fn resolve_dependency(
    agent: &ureq::Agent,
    version: &str,
    dep: &Dependency,
) -> Result<Option<Candidate>> {
    if let Some(vid) = dep.version_id.as_deref() {
        if let Ok(c) = fetch_version(agent, vid) {
            return Ok(Some(c));
        }
        // Ha a konkrét verzió nem érhető el, projekt + MC verzió alapján keresünk.
    }
    let Some(project_id) = dep.project_id.as_deref() else {
        return Ok(None);
    };
    let candidates = fetch_candidates(agent, project_id, version)?;
    Ok(select_candidate(&candidates, version).cloned())
}

fn install_dependencies(
    agent: &ureq::Agent,
    paths: &Paths,
    version: &str,
    candidate: &Candidate,
    reporter: &mut Reporter<'_>,
    visited: &mut Vec<String>,
    depth: usize,
) -> Result<()> {
    for dep in &candidate.dependencies {
        if dep.dependency_type != "required" {
            continue;
        }
        if depth > MAX_DEPENDENCY_DEPTH {
            reporter.log("A függőségi lánc túl mély, a további függőségek kimaradnak.");
            return Ok(());
        }
        let seen = |key: &str| visited.iter().any(|v| v == key);
        let project_seen = dep.project_id.as_deref().map(seen).unwrap_or(false);
        let version_seen = dep.version_id.as_deref().map(seen).unwrap_or(false);
        if project_seen || version_seen {
            continue;
        }
        let dep_candidate = match resolve_dependency(agent, version, dep)? {
            Some(c) => c,
            None => {
                let name = dep
                    .project_id
                    .clone()
                    .or_else(|| dep.version_id.clone())
                    .unwrap_or_default();
                reporter.log(format!("Függőség nem található: {name}"));
                continue;
            }
        };
        // Ha közben kiderült, hogy ugyanaz a projekt/verzió már szerepelt, kihagyjuk.
        if (!dep_candidate.id.is_empty() && seen(&dep_candidate.id))
            || (!dep_candidate.project_id.is_empty() && seen(&dep_candidate.project_id))
        {
            continue;
        }
        if !dep_candidate.id.is_empty() {
            visited.push(dep_candidate.id.clone());
        }
        if !dep_candidate.project_id.is_empty() {
            visited.push(dep_candidate.project_id.clone());
        }
        install_candidate(agent, paths, version, &dep_candidate, reporter, true)?;
        install_dependencies(
            agent,
            paths,
            version,
            &dep_candidate,
            reporter,
            visited,
            depth + 1,
        )?;
    }
    Ok(())
}

/// A projekt legfrissebb Fabric + MC verzió kompatibilis fájljának letöltése
/// a `mods/` könyvtárba, a required függőségek automatikus telepítésével.
pub fn install(
    agent: &ureq::Agent,
    paths: &Paths,
    version: &str,
    project_id: &str,
    reporter: &mut Reporter<'_>,
) -> Result<ModEntry> {
    let candidates = fetch_candidates(agent, project_id, version)?;
    let chosen = select_candidate(&candidates, version)
        .cloned()
        .ok_or_else(|| Error::other("nincs ehhez a verzióhoz kompatibilis Modrinth fájl"))?;

    let mut visited: Vec<String> = vec![project_id.trim().to_string()];
    if !chosen.id.is_empty() {
        visited.push(chosen.id.clone());
    }
    if !chosen.project_id.is_empty() {
        visited.push(chosen.project_id.clone());
    }

    // A fő mod mindig (újra) letöltődik, a függőségek csak hiány esetén.
    let main = install_candidate(agent, paths, version, &chosen, reporter, false)?;
    install_dependencies(agent, paths, version, &chosen, reporter, &mut visited, 1)?;
    Ok(main)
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
        assert_eq!(
            version_url("OihdIimA"),
            "https://api.modrinth.com/v2/version/OihdIimA"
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
                "dependencies": [
                    {"version_id": null, "project_id": "P7dR8mSH", "dependency_type": "required"},
                    {"version_id": "b4hTi3mo", "project_id": null, "dependency_type": "optional"}
                ]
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

        let candidate = candidate_from_raw(versions.into_iter().next().unwrap()).unwrap();
        assert_eq!(candidate.id, "OihdIimA");
        assert_eq!(candidate.project_id, "AANobbMI");
        assert_eq!(candidate.version_number, "mc1.20.1-0.5.13-fabric");
        assert_eq!(candidate.game_versions, vec!["1.20.1".to_string()]);
        assert_eq!(candidate.filename, "sodium-fabric-0.5.13+mc1.20.1.jar");
        assert_eq!(candidate.dependencies.len(), 2);
        assert_eq!(candidate.dependencies[0].project_id.as_deref(), Some("P7dR8mSH"));
        assert_eq!(candidate.dependencies[0].dependency_type, "required");
        assert_eq!(candidate.dependencies[1].version_id.as_deref(), Some("b4hTi3mo"));
        assert_eq!(candidate.dependencies[1].project_id, None);
    }

    #[test]
    fn version_token_matches_whole_versions_only() {
        assert!(contains_version_token("sodium-fabric-mc1.19.4-0.4.10+build.24.jar", "1.19.4"));
        assert!(contains_version_token("sodium-extra-0.4.18+mc1.19.4-build.100.jar", "1.19.4"));
        assert!(!contains_version_token("sodium-extra-0.4.19+mc1.19.3-build.101.jar", "1.19.4"));
        assert!(!contains_version_token("sodium-extra-0.4.19+mc1.19.40-build.101.jar", "1.19.4"));
        assert!(!contains_version_token("fabric-api-0.87.2+1.19.40.jar", "1.19.4"));
        assert!(contains_version_token("fabric-api-0.87.2+1.19.4.jar", "1.19.4"));
        assert!(!contains_version_token("mod-1.20.1.jar", "1.20"));
        assert!(contains_version_token("mod-1.20.jar", "1.20"));
        assert!(!contains_version_token("", "1.20.1"));
        assert!(!contains_version_token("mod.jar", ""));
    }

    fn candidate(
        id: &str,
        version_number: &str,
        filename: &str,
        game_versions: &[&str],
    ) -> Candidate {
        Candidate {
            id: id.to_string(),
            project_id: "PROJ".to_string(),
            version_number: version_number.to_string(),
            game_versions: game_versions.iter().map(|s| s.to_string()).collect(),
            filename: filename.to_string(),
            url: format!("https://example.invalid/{filename}"),
            sha1: None,
            size: 0,
            dependencies: Vec::new(),
        }
    }

    #[test]
    fn selects_build_matching_mc_version() {
        // A sodium-extra valós esete: a legfrissebb 0.4.19 csak mc1.19.3 nevet
        // visel (bár jelöli az 1.19.4-et is), a 0.4.18 kifejezetten 1.19.4-es.
        let candidates = vec![
            candidate(
                "new",
                "mc1.19.3-0.4.19",
                "sodium-extra-0.4.19+mc1.19.3-build.101.jar",
                &["1.19.3", "1.19.4"],
            ),
            candidate(
                "old",
                "mc1.19.4-0.4.18",
                "sodium-extra-0.4.18+mc1.19.4-build.100.jar",
                &["1.19.4"],
            ),
        ];
        let picked = select_candidate(&candidates, "1.19.4").unwrap();
        assert_eq!(picked.id, "old");

        // Ha a fájlnévben egyik sem szerepel, a csak ezt támogató nyer.
        let candidates = vec![
            candidate("a", "v2", "mod-2.jar", &["1.19.3", "1.19.4"]),
            candidate("b", "v1", "mod-1.jar", &["1.19.4"]),
        ];
        assert_eq!(select_candidate(&candidates, "1.19.4").unwrap().id, "b");

        // Ha mindkettő több verziót támogat és nincs névben token, az első.
        let candidates = vec![
            candidate("a", "v2", "mod-2.jar", &["1.19.3", "1.19.4"]),
            candidate("b", "v1", "mod-1.jar", &["1.19.4", "1.20.1"]),
        ];
        assert_eq!(select_candidate(&candidates, "1.19.4").unwrap().id, "a");

        // A névben token szereplő nyer a csak-verzió jelölt előtt is, ha mindkettő illik.
        let candidates = vec![
            candidate("a", "v2", "mod-2.jar", &["1.19.4"]),
            candidate("b", "v1", "mod-mc1.19.4.jar", &["1.19.4"]),
        ];
        assert_eq!(select_candidate(&candidates, "1.19.4").unwrap().id, "b");

        assert!(select_candidate(&[], "1.19.4").is_none());
    }
}