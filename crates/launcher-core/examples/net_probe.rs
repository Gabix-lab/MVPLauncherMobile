//! Kézi hálózati próba: `cargo run -p launcher-core --example net_probe`.
//! A valódi Mojang / Fabric / Modrinth végpontokat hívja a launcher HTTP
//! kliensével (ureq + rustls ring provider + webpki gyökerek).

use launcher_core::{fabric, modrinth, net, version};

fn main() {
    let agent = net::agent().expect("HTTP kliens");
    let manifest = version::fetch_manifest(&agent).expect("Mojang manifest");
    println!("manifest: {} verzió", manifest.versions.len());

    for v in ["1.19.4", "1.20", "1.20.1"] {
        let entry = manifest.find(v).expect("verzió a manifestben");
        let json = version::fetch_version_json(&agent, &entry.url).expect("verzió JSON");
        let libs = version::resolve_libraries(&json, &version::Env::android("arm64"));
        let non_native = libs.iter().filter(|l| !l.native).count();
        let client_size = json
            .downloads
            .as_ref()
            .and_then(|d| d.client.as_ref())
            .and_then(|c| c.size)
            .unwrap_or(0);
        println!(
            "{v}: main={} libs={} (nem natív: {}) kliens={} B assetIndex={} java={}",
            json.main_class,
            libs.len(),
            non_native,
            client_size,
            json.asset_index.as_ref().map(|a| a.id.as_str()).unwrap_or("?"),
            json.java_version.as_ref().map(|j| j.major_version).unwrap_or(0)
        );
    }

    let asset_ref = manifest
        .find("1.19.4")
        .map(|e| version::fetch_version_json(&agent, &e.url).unwrap())
        .unwrap()
        .asset_index
        .unwrap();
    let idx_bytes = net::get_bytes(&agent, &asset_ref.url).expect("asset index");
    let idx: version::AssetIndex = serde_json::from_slice(&idx_bytes).expect("asset index JSON");
    println!(
        "1.19.4 asset index: {} objektum, {} B (várt {} B, sha1 stimmel: {})",
        idx.objects.len(),
        idx_bytes.len(),
        asset_ref.size,
        net::sha1_bytes(&idx_bytes).eq_ignore_ascii_case(&asset_ref.sha1)
    );

    let loader = fabric::latest_loader_version(&agent, "1.20.1").expect("Fabric loader");
    let profile = fabric::fetch_profile(&agent, "1.20.1", &loader).expect("Fabric profil");
    let flibs = version::resolve_libraries(&profile, &version::Env::android("arm64"));
    println!(
        "fabric {loader}: id={} inherits={:?} main={} libs={}",
        profile.id,
        profile.inherits_from,
        profile.main_class,
        flibs.len()
    );

    let hits = modrinth::search(&agent, "sodium", "1.20.1", 3).expect("Modrinth keresés");
    for h in &hits {
        println!(
            "modrinth: {} [{}] {} letöltés, icon={}",
            h.title,
            h.slug,
            h.downloads,
            h.icon_url.as_deref().unwrap_or("-")
        );
    }
    let versions = modrinth::fetch_versions(&agent, "sodium", "1.20.1").expect("Modrinth verziók");
    println!(
        "sodium 1.20.1 fájlok: {} db, első: {:?}",
        versions.len(),
        versions.first().map(|v| (v.0.as_str(), v.3))
    );

    // Egy kis mod letöltése és SHA-1 ellenőrzése (nem írunk lemezre).
    if let Some((file, url, sha1, size)) = versions.first() {
        let bytes = net::get_bytes(&agent, url).expect("mod letöltés");
        println!(
            "letöltés: {file} {} B, méret egyezik={} sha1 egyezik={}",
            bytes.len(),
            *size == bytes.len() as u64,
            sha1.as_deref()
                .map(|s| net::sha1_bytes(&bytes).eq_ignore_ascii_case(s))
                .unwrap_or(true)
        );
    }
}
