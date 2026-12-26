//! Indítási terv: a telepített fájlokból összeállítja a JVM indításához
//! szükséges classpath-ot, JVM- és játék-argumentumokat. A terv JSON-ként
//! átadható a natív hídnak / a felületnek; a tényleges JVM indítás (M2) ezt
//! a tervet használja majd.

use crate::error::{Error, Result};
use crate::java::Abi;
use crate::paths::{normalize_version, Paths};
use crate::settings::Settings;
use crate::version::{
    collect_arguments, dedupe_libraries, resolve_libraries, Env, VersionJson,
};
use md5::{Digest, Md5};
use serde::Serialize;
use std::collections::HashMap;
use std::fs;
use std::path::Path;

pub const LAUNCHER_NAME: &str = "mvp-launcher-mobile";
pub const LAUNCHER_VERSION: &str = env!("CARGO_PKG_VERSION");
pub const DEFAULT_WIDTH: &str = "854";
pub const DEFAULT_HEIGHT: &str = "480";

/// Offline UUID: `MD5("OfflinePlayer:" + név)` v3 UUID formátumban.
pub fn offline_uuid(name: &str) -> String {
    let mut hasher = Md5::new();
    hasher.update(format!("OfflinePlayer:{name}").as_bytes());
    let mut bytes: [u8; 16] = hasher.finalize().into();
    bytes[6] = (bytes[6] & 0x0f) | 0x30; // version 3
    bytes[8] = (bytes[8] & 0x3f) | 0x80; // RFC 4122 variant
    let h = hex::encode(bytes);
    format!(
        "{}-{}-{}-{}-{}",
        &h[0..8],
        &h[8..12],
        &h[12..16],
        &h[16..20],
        &h[20..32]
    )
}

/// A desktop `BuildJavaArguments` presetjeivel egyező JVM argumentumok.
pub fn java_preset_args(preset: &str, java_args: &str) -> Vec<String> {
    let fixed = |list: &[&str]| list.iter().map(|s| s.to_string()).collect::<Vec<_>>();
    match preset {
        "G1GC" => fixed(&[
            "-XX:+UnlockExperimentalVMOptions",
            "-XX:+UseG1GC",
            "-XX:G1NewSizePercent=30",
            "-XX:G1MaxNewSizePercent=40",
            "-XX:G1HeapRegionSize=8M",
            "-XX:G1ReservePercent=20",
            "-XX:G1HeapWastePercent=5",
            "-XX:G1MixedGCCountTarget=4",
            "-XX:InitiatingHeapOccupancyPercent=15",
            "-XX:G1MixedGCLiveThresholdPercent=90",
            "-XX:G1RSetUpdatingPauseTimePercent=5",
            "-XX:SurvivorRatio=32",
            "-XX:+PerfDisableSharedMem",
            "-XX:MaxTenuringThreshold=1",
            "-XX:+UseStringDeduplication",
            "-XX:+ParallelRefProcEnabled",
            "-XX:MaxGCPauseMillis=200",
        ]),
        "ZGC" => fixed(&[
            "-XX:+UnlockExperimentalVMOptions",
            "-XX:+UseZGC",
            "-XX:+UseStringDeduplication",
            "-XX:+ParallelRefProcEnabled",
            "-XX:ZCollectionInterval=5",
            "-XX:ZAllocationSpikeTolerance=2",
        ]),
        "Custom" => java_args
            .split_whitespace()
            .map(|s| s.to_string())
            .collect(),
        _ => Vec::new(),
    }
}

/// `--quickPlayMultiplayer` csak 1.20+ verziókon létezik; 1.19.4-en kihagyjuk.
pub fn supports_quick_play(version: &str) -> bool {
    matches!(normalize_version(version).as_str(), "1.20" | "1.20.1")
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LaunchPlan {
    pub version: String,
    pub fabric_id: Option<String>,
    pub main_class: String,
    pub classpath: Vec<String>,
    pub jvm_args: Vec<String>,
    pub game_args: Vec<String>,
    pub game_dir: String,
    pub assets_dir: String,
    pub natives_dir: String,
    pub java_home: String,
    pub jvm_library: String,
    pub memory_mb: i32,
    pub username: String,
    pub uuid: String,
    pub auto_join: Option<String>,
    pub asset_index: String,
    pub notes: Vec<String>,
    pub summary: String,
}

fn read_version_json(path: &Path) -> Result<VersionJson> {
    let text = fs::read_to_string(path).map_err(|e| {
        Error::other(format!(
            "nem olvasható a verzió JSON ({}): {e}",
            path.display()
        ))
    })?;
    Ok(serde_json::from_str(&text)?)
}

/// A `${...}` változók behelyettesítése. Az ismeretlen változókat
/// változatlanul hagyja (a Mojang argumentumokban ilyen nincs a támogatott
/// verziókban).
fn substitute(template: &str, vars: &HashMap<&str, String>) -> String {
    let mut out = String::with_capacity(template.len());
    let mut rest = template;
    while let Some(start) = rest.find("${") {
        out.push_str(&rest[..start]);
        let after = &rest[start + 2..];
        if let Some(end) = after.find('}') {
            let key = &after[..end];
            match vars.get(key) {
                Some(value) => out.push_str(value),
                None => {
                    out.push_str("${");
                    out.push_str(key);
                    out.push('}');
                }
            }
            rest = &after[end + 1..];
        } else {
            out.push_str("${");
            rest = after;
        }
    }
    out.push_str(rest);
    out
}

fn substitute_all(args: &[String], vars: &HashMap<&str, String>) -> Vec<String> {
    args.iter().map(|a| substitute(a, vars)).collect()
}

fn parse_args(value: Option<&crate::version::Arguments>, env: &Env) -> (Vec<String>, Vec<String>) {
    let Some(args) = value else {
        return (Vec::new(), Vec::new());
    };
    (
        collect_arguments(&args.jvm, env),
        collect_arguments(&args.game, env),
    )
}

fn legacy_game_args(version: &VersionJson) -> Vec<String> {
    version
        .minecraft_arguments
        .as_deref()
        .map(|s| s.split_whitespace().map(|x| x.to_string()).collect())
        .unwrap_or_default()
}

/// Android-specifikus futtatókörnyezet a Pojav-féle renderelő réteghez
/// (LWJGL + GLFW stub + GL4ES + OpenAL).
///
/// Ezeket a Kotlin héj adja át (natív könyvtár, képernyőméret, Android
/// verzió, időzóna); a `BuildJavaArguments` a belőlük származó JVM-opciókat
/// fűzi a tervhez.
#[derive(Debug, Clone)]
pub struct AndroidRuntime {
    /// Az APK natív könyvtára (`applicationInfo.nativeLibraryDir`), ahonnan a
    /// `libpojavexec.so`, `libgl4es_114.so`, `libopenal.so` stb. betöltődnek.
    pub native_lib_dir: String,
    /// A Pojav-féle LWJGL/GLFW osztályokat tartalmazó jar abszolút útvonala.
    pub lwjgl_jar: String,
    /// A GLFW stub ablakának kezdeti mérete (a képernyő mérete).
    pub window_width: u32,
    pub window_height: u32,
    /// Android verzió (`Build.VERSION.RELEASE`), a `-Dos.version=Android-…`-hoz.
    pub os_version: String,
    /// Időzóna azonosítója (`TimeZone.getDefault().getID()`).
    pub timezone: String,
    /// Nyelv (`Locale.getDefault().getLanguage()`).
    pub language: String,
    /// A `-Dext.net.resolvPath` által hivatkozott `resolv.conf` útvonala.
    pub resolv_conf: String,
    /// A készülék legmagasabb OpenGL ES főverziója (2 vagy 3). GLES2-only
    /// eszközön (pl. régi emulátor) a GL4ES-nek GLES2 kontextus kell.
    pub gl_es_version: u32,
}

/// Az indítási terv összeállítása a telepített fájlokból (a Pojav-féle
/// renderelő réteg nélkül; az `api_prepare_launch` és a tesztek használják).
pub fn build_plan(
    paths: &Paths,
    settings: &Settings,
    version: &str,
    abi: Abi,
) -> Result<LaunchPlan> {
    build_plan_inner(paths, settings, version, abi, None)
}

/// Az indítási terv összeállítása az Androidos renderelő réteggel: a
/// `lwjgl-glfw-classes.jar` a classpath elejére kerül, a JVM-opciók pedig a
/// Pojav-féle GLFW stub/GL4ES/OpenAL beállításokat kapják.
pub fn build_plan_android(
    paths: &Paths,
    settings: &Settings,
    version: &str,
    abi: Abi,
    runtime: &AndroidRuntime,
) -> Result<LaunchPlan> {
    build_plan_inner(paths, settings, version, abi, Some(runtime))
}

fn build_plan_inner(
    paths: &Paths,
    settings: &Settings,
    version: &str,
    abi: Abi,
    android: Option<&AndroidRuntime>,
) -> Result<LaunchPlan> {
    let version = normalize_version(version);
    let env = Env::android(abi.os_arch());

    let vanilla_path = paths.version_json(&version);
    if !vanilla_path.is_file() {
        return Err(Error::other(format!(
            "A Minecraft {version} még nincs telepítve. Előbb töltsd le a Játék fülön."
        )));
    }
    let vanilla = read_version_json(&vanilla_path)?;
    crate::version::validate_version_json(&vanilla)?;

    // Fabric profil, ha az instance-ban van marker és a verzió JSON is megvan.
    let mut fabric_id: Option<String> = None;
    let mut fabric: Option<VersionJson> = None;
    if let Ok(marker) = fs::read_to_string(paths.fabric_marker(&version)) {
        let id = marker.trim().to_string();
        if !id.is_empty() && paths.version_json(&id).is_file() {
            let profile = read_version_json(&paths.version_json(&id))?;
            crate::version::validate_version_json(&profile)?;
            fabric_id = Some(id);
            fabric = Some(profile);
        }
    }

    let mut notes: Vec<String> = Vec::new();

    // Könyvtárak: vanilla + Fabric, szabályok szerint szűrve, duplikátumok nélkül.
    let mut libraries = resolve_libraries(&vanilla, &env);
    if let Some(f) = &fabric {
        libraries.extend(resolve_libraries(f, &env));
    }
    let libraries = dedupe_libraries(&libraries);

    // Classpath: vanilla kliens jar + nem-natív, nem-LWJGL könyvtárak.
    // Androidon a LWJGL-t a Pojav féle komponensek adják (M2).
    let parent_id = vanilla.id.clone();
    let client_jar = paths.version_jar(&parent_id);
    if !client_jar.is_file() {
        return Err(Error::other(format!(
            "Hiányzik a kliens jar ({}). Előbb töltsd le a Játék fülön.",
            client_jar.display()
        )));
    }
    let mut classpath: Vec<String> = vec![client_jar.to_string_lossy().into_owned()];
    // A Pojav-féle LWJGL + GLFW stub jar a classpath elejére kerül, hogy a
    // vanilla/Fabric LWJGL hivatkozások ezt találják meg.
    if let Some(rt) = android {
        if !rt.lwjgl_jar.is_empty() && !classpath.contains(&rt.lwjgl_jar) {
            classpath.insert(0, rt.lwjgl_jar.clone());
        }
    }
    let mut missing: Vec<String> = Vec::new();
    for lib in &libraries {
        if lib.native || lib.lwjgl {
            continue;
        }
        let path = paths.library_file(&lib.path);
        if path.is_file() {
            classpath.push(path.to_string_lossy().into_owned());
        } else {
            missing.push(lib.path.clone());
        }
    }
    if !missing.is_empty() {
        return Err(Error::other(format!(
            "Hiányos telepítés: {} könyvtár nem található (pl. {}). Töltsd le újra a Játék fülön.",
            missing.len(),
            missing[0]
        )));
    }
    let _ = &mut notes;

    let (main_class, asset_index_name) = match &fabric {
        Some(f) => (
            f.main_class.clone(),
            f.assets
                .clone()
                .or_else(|| f.asset_index.as_ref().map(|a| a.id.clone()))
                .unwrap_or_else(|| vanilla.assets.clone().unwrap_or_default()),
        ),
        None => (vanilla.main_class.clone(), vanilla.assets.clone().unwrap_or_default()),
    };
    let asset_index_name = fabric
        .as_ref()
        .and_then(|f| f.asset_index.as_ref().map(|a| a.id.clone()))
        .or_else(|| vanilla.asset_index.as_ref().map(|a| a.id.clone()))
        .unwrap_or(asset_index_name);

    // Argumentumok: vanilla, majd a Fabric profil sajátjai.
    let (mut jvm_args, mut game_args) = parse_args(vanilla.arguments.as_ref(), &env);
    if vanilla.arguments.is_none() {
        game_args = legacy_game_args(&vanilla);
    }
    if let Some(f) = &fabric {
        let (fj, fg) = parse_args(f.arguments.as_ref(), &env);
        jvm_args.extend(fj);
        game_args.extend(fg);
    }

    let profile = settings.active_profile();
    let username = profile.name.clone();
    // Microsoft-fióknál a Minecraft-profil UUID-ja és tokene kell (`--userType msa`),
    // offline profilnál az offline UUID és a `legacy` típus marad.
    let (uuid, access_token, xuid, user_type) = if profile.is_microsoft() {
        let uuid = if profile.uuid.trim().is_empty() {
            offline_uuid(&username)
        } else {
            profile.uuid.clone()
        };
        let access_token = if profile.access_token.trim().is_empty() {
            "0".to_string()
        } else {
            profile.access_token.clone()
        };
        (
            uuid,
            access_token,
            profile.xuid.clone(),
            "msa".to_string(),
        )
    } else {
        (
            offline_uuid(&username),
            "0".to_string(),
            String::new(),
            "legacy".to_string(),
        )
    };
    let version_name = fabric_id.clone().unwrap_or_else(|| version.clone());

    let native_dir = paths.natives_dir(&version);
    let instance_dir = paths.instance_dir(&version);
    let asset_root = paths.assets_dir();
    let libraries_dir = paths.libraries_dir();
    let joined_classpath = classpath.join(":");

    let mut vars: HashMap<&str, String> = HashMap::new();
    vars.insert("natives_directory", native_dir.to_string_lossy().into_owned());
    vars.insert("launcher_name", LAUNCHER_NAME.to_string());
    vars.insert("launcher_version", LAUNCHER_VERSION.to_string());
    vars.insert("classpath", joined_classpath);
    vars.insert("classpath_separator", ":".to_string());
    vars.insert("library_directory", libraries_dir.to_string_lossy().into_owned());
    vars.insert("auth_player_name", username.clone());
    vars.insert("version_name", version_name.clone());
    vars.insert("game_directory", instance_dir.to_string_lossy().into_owned());
    vars.insert("assets_root", asset_root.to_string_lossy().into_owned());
    vars.insert("assets_index_name", asset_index_name.clone());
    vars.insert("auth_uuid", uuid.clone());
    vars.insert("auth_access_token", access_token);
    vars.insert("clientid", String::new());
    vars.insert("auth_xuid", xuid);
    vars.insert("user_type", user_type);
    vars.insert(
        "version_type",
        if vanilla.kind.trim().is_empty() {
            "release".to_string()
        } else {
            vanilla.kind.clone()
        },
    );
    vars.insert("user_properties", "{}".to_string());
    // Androidon a jatekablak a tenyleges feluletmerettel induljon (fekvo
    // tajolasnal 1600x720), ne a PC-s 854x480-cal; a Minecraft Window
    // kurzor-konverzioja ebbol a meretbol szamol.
    let (res_width, res_height) = match android {
        Some(rt) if rt.window_width > 0 && rt.window_height > 0 => {
            (rt.window_width.to_string(), rt.window_height.to_string())
        }
        _ => (DEFAULT_WIDTH.to_string(), DEFAULT_HEIGHT.to_string()),
    };
    vars.insert("resolution_width", res_width);
    vars.insert("resolution_height", res_height);

    let mut jvm_args = substitute_all(&jvm_args, &vars);
    let mut game_args = substitute_all(&game_args, &vars);

    // Log4j konfiguráció (ha le van töltve).
    if let Some(client_log) = vanilla
        .logging
        .as_ref()
        .and_then(|l| l.client.as_ref())
    {
        if let (Some(args), Some(file)) = (&client_log.argument, &client_log.file) {
            let file_id = file
                .id
                .clone()
                .filter(|s| !s.trim().is_empty())
                .unwrap_or_else(|| "client-1.12.xml".to_string());
            let cfg_path = paths.log_configs_dir().join(&file_id);
            if cfg_path.is_file() && !jvm_args.iter().any(|a| a.starts_with("-Dlog4j.configurationFile=")) {
                let mut log_vars = vars.clone();
                log_vars.insert("path", cfg_path.to_string_lossy().into_owned());
                jvm_args.insert(0, substitute(args, &log_vars));
            }
        }
    }

    // Pojav-féle renderelő réteg JVM-opciói (LWJGL 3 + GLFW stub + GL4ES +
    // OpenAL). A `-Djava.library.path` értékét a natív könyvtárral bővítjük,
    // innen töltődnek be a `.so`-k (libpojavexec, libgl4es_114, libopenal…).
    if let Some(rt) = android {
        let native = rt.native_lib_dir.trim_end_matches('/');
        let mut upsert = |args: &mut Vec<String>, key: &str, value: &str| {
            let prefix = format!("-D{key}=");
            if let Some(pos) = args.iter().position(|a| a.starts_with(&prefix)) {
                args[pos] = format!("{prefix}{value}");
            } else {
                args.push(format!("{prefix}{value}"));
            }
        };
        let lib_path_prefix = "-Djava.library.path=";
        if let Some(pos) = jvm_args.iter().position(|a| a.starts_with(lib_path_prefix)) {
            let current = jvm_args[pos][lib_path_prefix.len()..].to_string();
            if !current.split(':').any(|p| p == native) {
                jvm_args[pos] = format!("{lib_path_prefix}{current}:{native}");
            }
        } else {
            jvm_args.push(format!("{lib_path_prefix}{native}"));
        }
        upsert(&mut jvm_args, "org.lwjgl.opengl.libname", "libgl4es_114.so");
        upsert(
            &mut jvm_args,
            "org.lwjgl.freetype.libname",
            &format!("{native}/libfreetype.so"),
        );
        upsert(&mut jvm_args, "org.lwjgl.librarypath", native);
        upsert(
            &mut jvm_args,
            "glfwstub.windowWidth",
            &rt.window_width.to_string(),
        );
        upsert(
            &mut jvm_args,
            "glfwstub.windowHeight",
            &rt.window_height.to_string(),
        );
        upsert(&mut jvm_args, "glfwstub.initEgl", "false");
        upsert(&mut jvm_args, "fml.earlyprogresswindow", "false");
        upsert(&mut jvm_args, "loader.disable_forked_guis", "true");
        upsert(&mut jvm_args, "jdk.lang.Process.launchMechanism", "FORK");
        upsert(&mut jvm_args, "log4j2.formatMsgNoLookups", "true");
        upsert(&mut jvm_args, "os.name", "Linux");
        if !rt.os_version.trim().is_empty() {
            upsert(
                &mut jvm_args,
                "os.version",
                &format!("Android-{}", rt.os_version.trim()),
            );
        }
        if !rt.language.trim().is_empty() {
            upsert(&mut jvm_args, "user.language", rt.language.trim());
        }
        if !rt.timezone.trim().is_empty() {
            upsert(&mut jvm_args, "user.timezone", rt.timezone.trim());
        }
        upsert(&mut jvm_args, "jna.boot.library.path", native);
        if !rt.resolv_conf.trim().is_empty() {
            upsert(&mut jvm_args, "ext.net.resolvPath", rt.resolv_conf.trim());
        }
        // A GLES-verzió a Rust natív oldalnak is kell (POJAV_RENDERER /
        // LIBGL_ES környezeti változók a JVM létrehozása előtt).
        let gl_es = if rt.gl_es_version == 2 { 2 } else { 3 };
        upsert(&mut jvm_args, "mvp.glEsVersion", &gl_es.to_string());
        // A JVM a `/proc/cpuinfo` helyett az `ActiveProcessorCount`-ot vegye
        // figyelembe (Pojav: a telefon valódi magszáma).
        let cpus = std::thread::available_parallelism()
            .map(|n| n.get())
            .unwrap_or(4);
        let proc_key = "-XX:ActiveProcessorCount=";
        if let Some(pos) = jvm_args.iter().position(|a| a.starts_with(proc_key)) {
            jvm_args[pos] = format!("{proc_key}{cpus}");
        } else {
            jvm_args.push(format!("{proc_key}{cpus}"));
        }
    }

    // Munkakönyvtár és temp: Androidon a folyamat cwd-je "/", ezért a relatív
    // útvonalak (pl. log4j `logs/latest.log`, JNA temp) az instance könyvtárába
    // kerüljenek, ne a gyökérbe.
    let tmp_dir = instance_dir.join("tmp");
    let _ = std::fs::create_dir_all(&tmp_dir);
    if !jvm_args.iter().any(|a| a.starts_with("-Duser.dir=")) {
        jvm_args.push(format!("-Duser.dir={}", instance_dir.to_string_lossy()));
    }
    if !jvm_args.iter().any(|a| a.starts_with("-Djava.io.tmpdir=")) {
        jvm_args.push(format!("-Djava.io.tmpdir={}", tmp_dir.to_string_lossy()));
    }

    // Memória és GC beállítások: a verzió JSON `-cp` argumentuma elé kerülnek.
    // 32 bites ABI-n a JVM címtartománya nem bír el 1024 MB-ot: fölötte a JVM
    // el sem indul, ezért ott a felső korlát `MAX_RAM_MB_32BIT`.
    let max_ram = if abi.is_32_bit() {
        crate::settings::MAX_RAM_MB_32BIT
    } else {
        crate::settings::MAX_RAM_MB
    };
    let ram = settings.ram_mb.clamp(crate::settings::MIN_RAM_MB, max_ram);
    if settings.ram_mb > max_ram {
        notes.push(format!(
            "A beállított RAM ({} MB) 32 bites ({}) eszközön túl sok: a JVM legfeljebb {} MB-ot kaphat, ezért {} MB lett kiválasztva.",
            settings.ram_mb, abi.id(), max_ram, ram
        ));
    }
    let mut mem_and_gc: Vec<String> = vec![
        format!("-Xmx{ram}M"),
        format!("-Xms{}M", ram.min(512)),
    ];
    mem_and_gc.extend(java_preset_args(&settings.java_preset, &settings.java_args));
    let cp_pos = jvm_args
        .iter()
        .position(|a| a == "-cp" || a == "-classpath")
        .unwrap_or(jvm_args.len());
    if !jvm_args.iter().any(|a| a.starts_with("-Xmx")) {
        jvm_args.splice(cp_pos..cp_pos, mem_and_gc);
    }

    // Automatikus csatlakozás: csak 1.20+ (1.19.4 még nem ismeri a quickPlayt).
    let mut auto_join = None;
    let address = settings.auto_join_address.trim().to_string();
    if settings.auto_join_enabled && !address.is_empty() {
        if supports_quick_play(&version) {
            game_args.push("--quickPlayMultiplayer".to_string());
            game_args.push(address.clone());
            auto_join = Some(address);
        } else {
            notes.push(format!(
                "Az automatikus csatlakozás ({address}) csak 1.20 és 1.20.1 verziókon működik; 1.19.4-en kihagyva."
            ));
        }
    }

    let summary = format!(
        "{}{} · {} könyvtár · {} MB · profil: {}",
        if fabric.is_some() { "Fabric " } else { "" },
        version,
        classpath.len(),
        ram,
        username
    );

    Ok(LaunchPlan {
        version: version.clone(),
        fabric_id,
        main_class,
        classpath,
        jvm_args,
        game_args,
        game_dir: instance_dir.to_string_lossy().into_owned(),
        assets_dir: asset_root.to_string_lossy().into_owned(),
        natives_dir: native_dir.to_string_lossy().into_owned(),
        java_home: paths.jre_dir().to_string_lossy().into_owned(),
        jvm_library: paths.jvm_library().to_string_lossy().into_owned(),
        memory_mb: ram,
        username,
        uuid,
        auto_join,
        asset_index: asset_index_name,
        notes,
        summary,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn offline_uuid_known_vectors() {
        assert_eq!(offline_uuid("Notch"), "b50ad385-829d-3141-a216-7e7d7539ba7f");
        assert_eq!(offline_uuid("Steve"), "5627dd98-e6be-3c21-b8a8-e92344183641");
        assert_eq!(offline_uuid("Player"), "a01e3843-e521-3998-958a-f459800e4d11");
        assert_ne!(offline_uuid("Gabix"), offline_uuid("gabix"));
        // v3 UUID: a 15. karakter '3', a 20. karakter 8/9/a/b.
        let u = offline_uuid("Gabix");
        assert_eq!(&u[14..15], "3");
        assert!(matches!(&u[19..20], "8" | "9" | "a" | "b"));
    }

    #[test]
    fn quick_play_version_gate() {
        assert!(!supports_quick_play("1.19.4"));
        assert!(supports_quick_play("1.20"));
        assert!(supports_quick_play("1.20.1"));
    }

    #[test]
    fn preset_args_match_desktop() {
        assert!(java_preset_args("Default", "").is_empty());
        let g1 = java_preset_args("G1GC", "");
        assert!(g1.contains(&"-XX:+UseG1GC".to_string()));
        assert!(g1.contains(&"-XX:MaxGCPauseMillis=200".to_string()));
        assert_eq!(g1.len(), 17);
        let zgc = java_preset_args("ZGC", "");
        assert!(zgc.contains(&"-XX:+UseZGC".to_string()));
        assert_eq!(java_preset_args("Custom", "-Dx=1  -Dy=2"), vec!["-Dx=1", "-Dy=2"]);
    }

    #[test]
    fn substitutes_variables() {
        let mut vars = HashMap::new();
        vars.insert("a", "A".to_string());
        vars.insert("classpath", "dx:dy".to_string());
        assert_eq!(substitute("-cp ${classpath}", &vars), "-cp dx:dy");
        assert_eq!(substitute("${a}-${a}", &vars), "A-A");
        assert_eq!(substitute("${ismeretlen} ${a}", &vars), "${ismeretlen} A");
        assert_eq!(substitute("nincs valtozo", &vars), "nincs valtozo");
    }

    fn write_fake_install(paths: &Paths, version: &str) {
        paths.ensure_instance_layout(version).unwrap();
        fs::create_dir_all(paths.version_dir(version)).unwrap();
        fs::create_dir_all(paths.libraries_dir().join("com/mojang/brigadier/1.0.18")).unwrap();
        fs::write(
            paths.library_file("com/mojang/brigadier/1.0.18/brigadier-1.0.18.jar"),
            b"jar",
        )
        .unwrap();
        fs::write(paths.version_jar(version), b"client").unwrap();
        fs::create_dir_all(paths.log_configs_dir()).unwrap();
        fs::write(paths.log_configs_dir().join("client-1.12.xml"), b"<cfg/>").unwrap();
        let json = format!(
            r#"{{
            "id": "{version}", "type": "release", "mainClass": "net.minecraft.client.main.Main",
            "assets": "5",
            "assetIndex": {{"id": "5", "sha1": "x", "size": 1, "totalSize": 1, "url": "https://example.invalid/5.json"}},
            "downloads": {{"client": {{"sha1": "x", "size": 1, "url": "https://example.invalid/client.jar"}}}},
            "javaVersion": {{"component": "java-runtime-gamma", "majorVersion": 17}},
            "libraries": [
                {{"name": "com.mojang:brigadier:1.0.18", "downloads": {{"artifact": {{"path": "com/mojang/brigadier/1.0.18/brigadier-1.0.18.jar", "sha1": "abc", "size": 3, "url": "https://libraries.minecraft.net/com/mojang/brigadier/1.0.18/brigadier-1.0.18.jar"}}}}}},
                {{"name": "org.lwjgl:lwjgl:3.3.1", "downloads": {{"artifact": {{"path": "org/lwjgl/lwjgl/3.3.1/lwjgl-3.3.1.jar", "sha1": "abc", "size": 3, "url": "https://libraries.minecraft.net/org/lwjgl/lwjgl/3.3.1/lwjgl-3.3.1.jar"}}}}}},
                {{"name": "org.lwjgl:lwjgl-glfw:3.3.1:natives-linux", "rules": [{{"action": "allow", "os": {{"name": "linux"}}}}], "downloads": {{"artifact": {{"path": "org/lwjgl/lwjgl-glfw/3.3.1/lwjgl-glfw-3.3.1-natives-linux.jar", "sha1": "abc", "size": 3, "url": "https://libraries.minecraft.net/x.jar"}}}}}},
                {{"name": "ca.weblite:java-objc-bridge:1.1", "rules": [{{"action": "allow", "os": {{"name": "osx"}}}}], "downloads": {{"artifact": {{"path": "ca/weblite/x.jar", "url": "https://libraries.minecraft.net/x.jar"}}}}}}
            ],
            "arguments": {{
                "game": ["--username", "${{auth_player_name}}", "--version", "${{version_name}}", "--gameDir", "${{game_directory}}", "--assetsDir", "${{assets_root}}", "--assetIndex", "${{assets_index_name}}", "--uuid", "${{auth_uuid}}", "--accessToken", "${{auth_access_token}}", "--clientId", "${{clientid}}", "--xuid", "${{auth_xuid}}", "--userType", "${{user_type}}", "--versionType", "${{version_type}}"],
                "jvm": [
                    {{"rules": [{{"action": "allow", "os": {{"name": "osx"}}}}], "value": ["-XstartOnFirstThread"]}},
                    {{"rules": [{{"action": "allow", "os": {{"arch": "x86"}}}}], "value": ["-Xss1M"]}},
                    "-Djava.library.path=${{natives_directory}}",
                    "-Dminecraft.launcher.brand=${{launcher_name}}",
                    "-Dminecraft.launcher.version=${{launcher_version}}",
                    "-cp", "${{classpath}}"
                ]
            }},
            "logging": {{"client": {{"argument": "-Dlog4j.configurationFile=${{path}}", "file": {{"id": "client-1.12.xml", "sha1": "x", "size": 1, "url": "https://example.invalid/client-1.12.xml"}}, "type": "log4j2-xml"}}}}
        }}"#
        );
        fs::write(paths.version_json(version), json).unwrap();
    }

    #[test]
    fn builds_vanilla_plan_without_fabric() {
        let dir = tempfile::tempdir().unwrap();
        let paths = Paths::new(dir.path());
        write_fake_install(&paths, "1.19.4");

        let mut settings = Settings::default();
        settings.set_offline_profile("Notch");
        settings.ram_mb = 2048;
        settings.auto_join_enabled = true;
        settings.auto_join_address = "play.example.org".into();

        let plan = build_plan(&paths, &settings, "1.19.4", Abi::Arm64).unwrap();
        assert_eq!(plan.version, "1.19.4");
        assert!(plan.fabric_id.is_none());
        assert_eq!(plan.main_class, "net.minecraft.client.main.Main");
        assert_eq!(plan.username, "Notch");
        assert_eq!(plan.uuid, "b50ad385-829d-3141-a216-7e7d7539ba7f");
        assert_eq!(plan.memory_mb, 2048);
        // Classpath: kliens jar + brigadier; LWJGL és natív jar nélkül.
        assert_eq!(plan.classpath.len(), 2);
        assert!(plan.classpath[0].ends_with("1.19.4.jar"));
        assert!(plan.classpath[1].ends_with("brigadier-1.0.18.jar"));

        // JVM argok: memória, log4j, manifest argok; osx és x86 szabályok kimaradnak.
        assert!(plan.jvm_args.contains(&"-Xmx2048M".to_string()));
        assert!(plan.jvm_args.contains(&"-Xms512M".to_string()));
        assert!(plan.jvm_args.iter().any(|a| a.starts_with("-Dlog4j.configurationFile=") && a.ends_with("client-1.12.xml")));
        assert!(plan.jvm_args.iter().any(|a| a == "-Djava.library.path=" || a.starts_with("-Djava.library.path=")));
        assert!(!plan.jvm_args.iter().any(|a| a == "-XstartOnFirstThread"));
        assert!(!plan.jvm_args.iter().any(|a| a == "-Xss1M"));
        assert!(!plan.jvm_args.iter().any(|a| a.contains("${")));

        // Játék argok: offline profil, legacy userType, 1.19.4-en nincs quickPlay.
        let g = &plan.game_args;
        let val = |flag: &str| g.iter().skip_while(|a| *a != flag).nth(1).cloned();
        assert_eq!(val("--username").as_deref(), Some("Notch"));
        assert_eq!(val("--uuid").as_deref(), Some("b50ad385-829d-3141-a216-7e7d7539ba7f"));
        assert_eq!(val("--userType").as_deref(), Some("legacy"));
        assert_eq!(val("--accessToken").as_deref(), Some("0"));
        assert_eq!(val("--versionName").as_deref(), None);
        assert_eq!(val("--version").as_deref(), Some("1.19.4"));
        assert_eq!(val("--assetIndex").as_deref(), Some("5"));
        assert_eq!(val("--gameDir").as_deref(), Some(paths.instance_dir("1.19.4").to_string_lossy().as_ref()));
        assert!(!g.iter().any(|a| a == "--quickPlayMultiplayer"));
        assert!(plan.auto_join.is_none());
        assert_eq!(plan.notes.len(), 1);
        assert!(plan.notes[0].contains("1.19.4"));
        assert_eq!(plan.asset_index, "5");
        assert!(plan.summary.contains("1.19.4"));
        assert!(plan.summary.contains("Notch"));
    }

    #[test]
    fn builds_plan_with_microsoft_profile() {
        let dir = tempfile::tempdir().unwrap();
        let paths = Paths::new(dir.path());
        write_fake_install(&paths, "1.19.4");

        let mut settings = Settings::default();
        settings.profiles = vec![crate::settings::Profile {
            name: "Steve".into(),
            kind: "Microsoft".into(),
            uuid: "069a79f4-44e9-4726-a5be-fca90e38aaf5".into(),
            access_token: "mc-token".into(),
            refresh_token: "msa-refresh".into(),
            xuid: "2535000000000001".into(),
            expires_at: 1_800_000_000,
        }];
        settings.selected_profile = "Steve".into();

        let plan = build_plan(&paths, &settings, "1.19.4", Abi::Arm64).unwrap();
        assert_eq!(plan.username, "Steve");
        assert_eq!(plan.uuid, "069a79f4-44e9-4726-a5be-fca90e38aaf5");
        assert!(plan.summary.contains("Steve"));
        let g = &plan.game_args;
        let val = |flag: &str| g.iter().skip_while(|a| *a != flag).nth(1).cloned();
        assert_eq!(val("--username").as_deref(), Some("Steve"));
        assert_eq!(val("--uuid").as_deref(), Some("069a79f4-44e9-4726-a5be-fca90e38aaf5"));
        assert_eq!(val("--accessToken").as_deref(), Some("mc-token"));
        assert_eq!(val("--xuid").as_deref(), Some("2535000000000001"));
        assert_eq!(val("--userType").as_deref(), Some("msa"));
    }

    #[test]
    fn builds_fabric_plan_with_quick_play_on_1_20_1() {
        let dir = tempfile::tempdir().unwrap();
        let paths = Paths::new(dir.path());
        write_fake_install(&paths, "1.20.1");

        // Fabric könyvtár + profil + marker.
        let fabric_dir = paths.library_file("net/fabricmc/fabric-loader/0.16.14");
        fs::create_dir_all(&fabric_dir).unwrap();
        fs::write(
            paths.library_file("net/fabricmc/fabric-loader/0.16.14/fabric-loader-0.16.14.jar"),
            b"jar",
        )
        .unwrap();
        let fabric_id = "fabric-loader-0.16.14-1.20.1";
        fs::create_dir_all(paths.version_dir(fabric_id)).unwrap();
        fs::write(
            paths.version_json(fabric_id),
            r#"{
                "id": "fabric-loader-0.16.14-1.20.1", "inheritsFrom": "1.20.1", "type": "release",
                "mainClass": "net.fabricmc.loader.impl.launch.knot.KnotClient",
                "arguments": {"game": [], "jvm": ["-DFabricMcEmu= net.minecraft.client.main.Main "]},
                "libraries": [{"name": "net.fabricmc:fabric-loader:0.16.14", "url": "https://maven.fabricmc.net/"}]
            }"#,
        )
        .unwrap();
        fs::write(paths.fabric_marker("1.20.1"), fabric_id).unwrap();

        let mut settings = Settings::default();
        settings.set_offline_profile("Gabix");
        settings.selected_version = "1.20.1".into();
        settings.auto_join_enabled = true;
        settings.auto_join_address = "play.example.org:25565".into();

        let plan = build_plan(&paths, &settings, "1.20.1", Abi::Arm64).unwrap();
        assert_eq!(plan.fabric_id.as_deref(), Some(fabric_id));
        assert_eq!(plan.main_class, "net.fabricmc.loader.impl.launch.knot.KnotClient");
        assert!(plan.classpath.iter().any(|p| p.ends_with("fabric-loader-0.16.14.jar")));
        // vanilla főosztály nem kerül a classpath-ra külön, csak a kliens jar.
        assert!(plan.jvm_args.contains(&"-DFabricMcEmu= net.minecraft.client.main.Main ".to_string()));
        let g = &plan.game_args;
        let val = |flag: &str| g.iter().skip_while(|a| *a != flag).nth(1).cloned();
        assert_eq!(val("--version").as_deref(), Some(fabric_id));
        assert_eq!(val("--quickPlayMultiplayer").as_deref(), Some("play.example.org:25565"));
        assert_eq!(plan.auto_join.as_deref(), Some("play.example.org:25565"));
        assert!(plan.notes.is_empty());
        assert!(plan.summary.contains("Fabric"));
        // A `-cp` után a classpath egyetlen argumentumként jelenik meg.
        let cp_idx = plan.jvm_args.iter().position(|a| a == "-cp").unwrap();
        assert!(plan.jvm_args[cp_idx + 1].contains(';').eq(&false));
        assert!(plan.jvm_args[cp_idx + 1].contains("fabric-loader-0.16.14.jar"));
    }

    #[test]
    fn android_plan_adds_pojav_runtime() {
        let dir = tempfile::tempdir().unwrap();
        let paths = Paths::new(dir.path());
        write_fake_install(&paths, "1.19.4");
        let settings = Settings::default();
        let rt = AndroidRuntime {
            native_lib_dir: "/data/app/me.gabix.mvplauncher/lib/arm64".into(),
            lwjgl_jar: "/files/runtime/lwjgl3/lwjgl-glfw-classes.jar".into(),
            window_width: 1600,
            window_height: 720,
            os_version: "13".into(),
            timezone: "Europe/Budapest".into(),
            language: "hu".into(),
            resolv_conf: "/files/resolv.conf".into(),
            gl_es_version: 3,
        };
        let plan = build_plan_android(&paths, &settings, "1.19.4", Abi::Arm64, &rt).unwrap();
        // A LWJGL/GLFW jar a classpath elején van, utána a kliens jar.
        assert_eq!(plan.classpath[0], rt.lwjgl_jar);
        assert!(plan.classpath.iter().any(|p| p.ends_with("1.19.4.jar")));
        // A `-cp` argumentum is tartalmazza a jar-t.
        let cp_idx = plan.jvm_args.iter().position(|a| a == "-cp").unwrap();
        assert!(plan.jvm_args[cp_idx + 1].starts_with(&rt.lwjgl_jar));
        let has = |arg: &str| plan.jvm_args.iter().any(|a| a == arg);
        assert!(has("-Dorg.lwjgl.opengl.libname=libgl4es_114.so"));
        assert!(has("-Dorg.lwjgl.freetype.libname=/data/app/me.gabix.mvplauncher/lib/arm64/libfreetype.so"));
        assert!(has("-Dorg.lwjgl.librarypath=/data/app/me.gabix.mvplauncher/lib/arm64"));
        assert!(plan.jvm_args.iter().any(|a| {
            a.starts_with("-Djava.library.path=")
                && a.ends_with(":/data/app/me.gabix.mvplauncher/lib/arm64")
                && a.contains("natives")
        }));
        assert!(has("-Dglfwstub.windowWidth=1600"));
        assert!(has("-Dglfwstub.windowHeight=720"));
        assert!(has("-Dglfwstub.initEgl=false"));
        assert!(has("-Dfml.earlyprogresswindow=false"));
        assert!(has("-Dloader.disable_forked_guis=true"));
        assert!(has("-Djdk.lang.Process.launchMechanism=FORK"));
        assert!(has("-Dlog4j2.formatMsgNoLookups=true"));
        assert!(has("-Dos.name=Linux"));
        assert!(has("-Dos.version=Android-13"));
        assert!(has("-Duser.language=hu"));
        assert!(has("-Duser.timezone=Europe/Budapest"));
        assert!(has("-Djna.boot.library.path=/data/app/me.gabix.mvplauncher/lib/arm64"));
        assert!(has("-Dext.net.resolvPath=/files/resolv.conf"));
        assert!(has("-Dmvp.glEsVersion=3"));
        // GLES2-only készüléken a terv 2-t kér.
        let rt2 = AndroidRuntime {
            gl_es_version: 2,
            ..rt
        };
        let plan2 = build_plan_android(&paths, &settings, "1.19.4", Abi::Arm64, &rt2).unwrap();
        assert!(plan2.jvm_args.iter().any(|a| a == "-Dmvp.glEsVersion=2"));
        assert!(plan
            .jvm_args
            .iter()
            .any(|a| a.starts_with("-XX:ActiveProcessorCount=")));
        // A jar nélküli (régi) terv változatlan marad.
        let legacy = build_plan(&paths, &settings, "1.19.4", Abi::Arm64).unwrap();
        assert_eq!(legacy.classpath.len(), 2);
        assert!(!legacy.jvm_args.iter().any(|a| a.contains("lwjgl")));
    }

    #[test]
    fn missing_install_is_reported() {
        let dir = tempfile::tempdir().unwrap();
        let paths = Paths::new(dir.path());
        let settings = Settings::default();
        let err = build_plan(&paths, &settings, "1.20", Abi::Arm64).unwrap_err();
        assert!(err.to_string().contains("nincs telepítve"));
    }

    #[test]
    fn android_32bit_plan_caps_ram() {
        let dir = tempfile::tempdir().unwrap();
        let paths = Paths::new(dir.path());
        write_fake_install(&paths, "1.19.4");
        let mut settings = Settings::default();
        settings.set_offline_profile("Gabix");
        settings.ram_mb = 2048;
        let rt = AndroidRuntime {
            native_lib_dir: "/data/app/me.gabix.mvplauncher/lib/arm".into(),
            lwjgl_jar: "/files/runtime/lwjgl3/lwjgl-glfw-classes.jar".into(),
            window_width: 1600,
            window_height: 720,
            os_version: "11".into(),
            timezone: "Europe/Budapest".into(),
            language: "hu".into(),
            resolv_conf: "/files/resolv.conf".into(),
            gl_es_version: 3,
        };
        let plan = build_plan_android(&paths, &settings, "1.19.4", Abi::Arm, &rt).unwrap();
        assert_eq!(plan.memory_mb, crate::settings::MAX_RAM_MB_32BIT);
        assert!(plan.jvm_args.contains(&"-Xmx768M".to_string()));
        assert!(!plan.jvm_args.iter().any(|a| a == "-Xmx2048M"));
        assert!(plan.notes.iter().any(|n| n.contains("768")));
        // 64 bites ABI-n a beállított érték marad.
        let plan64 = build_plan_android(&paths, &settings, "1.19.4", Abi::Arm64, &rt).unwrap();
        assert_eq!(plan64.memory_mb, 2048);
        assert!(plan64.jvm_args.contains(&"-Xmx2048M".to_string()));
    }
}
