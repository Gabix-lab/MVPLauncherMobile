//! JNI híd a Kotlin héj (`me.gabix.mvplauncher.NativeBridge`) és a `launcher-core`
//! Rust mag között.
//!
//! Minden exportált JNI függvény egy JSON karakterláncot ad vissza, és
//! `catch_unwind`-nel védett, így egy Rust pánik nem tudja leállítani az
//! Android folyamatot. A tényleges munka (letöltés, telepítés) háttérszálon
//! fut; a felület 500 ms-onként pollozza az állapotot és a friss naplósorokat.
//!
//! A JVM a `me.gabix.mvplauncher.NativeBridge` osztály natív metódusait a mangolt
//! `Java_me_gabix_mvplauncher_NativeBridge_*` szimbólumokon keresztül keresi
//! (a csomagnév aláhúzása `_1`-re kódolva).

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};

use jni::objects::{JClass, JString};
use jni::EnvUnowned;
use launcher_core::event::{Event, Reporter};
use launcher_core::java::Abi;
mod game;

use launcher_core::paths::{normalize_version, Paths, SUPPORTED_VERSIONS};
use launcher_core::settings::{Profile, Settings};
use launcher_core::{install, launch, microsoft, mods, modrinth, net, Error};
use serde_json::{json, Value};

const FALLBACK_ERROR: &str =
    r#"{"ok":false,"error":"Váratlan belső hiba történt a natív rétegben."}"#;

// ---------------------------------------------------------------------------
// Állapot
// ---------------------------------------------------------------------------

struct JobHandle {
    cancel: Arc<AtomicBool>,
}

impl JobHandle {
    fn cancel(&self) {
        self.cancel.store(true, Ordering::Relaxed);
    }
}

#[derive(Default)]
struct JobProgress {
    running: bool,
    finished: bool,
    success: bool,
    cancelled: bool,
    error: Option<String>,
    done: u64,
    total: u64,
    detail: String,
    /// A poll által még ki nem adott naplósorok.
    pending_logs: Vec<String>,
    /// Az utolsó befejezett feladat összegzése (pl. InstallSummary).
    result: Option<Value>,
}

impl JobProgress {
    fn push_log(&mut self, msg: impl AsRef<str>) {
        for line in msg.as_ref().lines() {
            let line = line.trim_end();
            if line.is_empty() {
                continue;
            }
            self.pending_logs.push(line.to_string());
        }
    }
}

/// A Kotlin héjtól kapott Android-futtatókörnyezet (a Pojav-féle renderelő
/// réteghez): natív könyvtár, képernyőméret, OS-verzió, időzóna, nyelv.
#[derive(Debug, Clone, Default)]
struct AndroidRuntimeInfo {
    native_lib_dir: String,
    os_version: String,
    timezone: String,
    language: String,
    window_width: u32,
    window_height: u32,
    gl_es_version: u32,
}

impl AndroidRuntimeInfo {
    fn parse(json_str: &str) -> Self {
        let mut info = AndroidRuntimeInfo {
            os_version: "13".to_string(),
            timezone: "UTC".to_string(),
            language: "en".to_string(),
            window_width: 854,
            window_height: 480,
            gl_es_version: 3,
            ..AndroidRuntimeInfo::default()
        };
        let Ok(value) = serde_json::from_str::<Value>(json_str) else {
            return info;
        };
        let text = |key: &str| {
            value
                .get(key)
                .and_then(|v| v.as_str())
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
        };
        if let Some(v) = text("nativeLibDir") {
            info.native_lib_dir = v;
        }
        if let Some(v) = text("osVersion") {
            info.os_version = v;
        }
        if let Some(v) = text("timezone") {
            info.timezone = v;
        }
        if let Some(v) = text("language") {
            info.language = v;
        }
        if let Some(w) = value.get("width").and_then(|v| v.as_u64()) {
            if w > 0 {
                info.window_width = w.min(16_384) as u32;
            }
        }
        if let Some(h) = value.get("height").and_then(|v| v.as_u64()) {
            if h > 0 {
                info.window_height = h.min(16_384) as u32;
            }
        }
        if let Some(g) = value.get("glEsVersion").and_then(|v| v.as_u64()) {
            if g == 2 {
                info.gl_es_version = 2;
            }
        }
        info
    }
}

struct Global {
    paths: Paths,
    abi: Abi,
    agent: ureq::Agent,
    job: Option<JobHandle>,
    progress: Arc<Mutex<JobProgress>>,
    runtime: AndroidRuntimeInfo,
}

static GLOBAL: Mutex<Option<Global>> = Mutex::new(None);

fn lock_global() -> MutexGuard<'static, Option<Global>> {
    GLOBAL.lock().unwrap_or_else(|e| e.into_inner())
}

fn not_initialized() -> Value {
    json!({"ok": false, "error": "A natív réteg még nincs inicializálva."})
}

/// Gyors pillanatkép a globális állapotból, hogy hálózati művelet közben ne
/// tartsuk fogva a globális mutexet (a poll addig is válaszolhasson).
struct Snapshot {
    paths: Paths,
    abi: Abi,
    agent: ureq::Agent,
    progress: Arc<Mutex<JobProgress>>,
    runtime: AndroidRuntimeInfo,
}

fn snapshot() -> Option<Snapshot> {
    let guard = lock_global();
    guard.as_ref().map(|g| Snapshot {
        paths: g.paths.clone(),
        abi: g.abi,
        agent: g.agent.clone(),
        progress: Arc::clone(&g.progress),
        runtime: g.runtime.clone(),
    })
}

#[cfg(target_os = "android")]
fn init_logging() {
    use std::sync::Once;
    static LOG_INIT: Once = Once::new();
    LOG_INIT.call_once(|| {
        let _ = android_logger::init_once(
            android_logger::Config::default()
                .with_tag("mvp-launcher")
                .with_max_level(log::LevelFilter::Info),
        );
    });
}

#[cfg(not(target_os = "android"))]
fn init_logging() {}

fn api_init(files_dir: &str, abi_str: &str, runtime_json: &str) -> Value {
    init_logging();
    let Some(abi) = Abi::parse(abi_str) else {
        return json!({"ok": false, "error": format!("nem támogatott ABI: {abi_str}")});
    };
    let agent = match net::agent() {
        Ok(agent) => agent,
        Err(e) => return json!({"ok": false, "error": e.to_string()}),
    };
    let paths = Paths::new(files_dir);
    if let Err(e) = std::fs::create_dir_all(paths.root()) {
        return json!({"ok": false, "error": format!("nem hozható létre a könyvtár: {e}")});
    }
    let settings = Settings::load(&paths.settings_file());
    let runtime = AndroidRuntimeInfo::parse(runtime_json);
    {
        let mut guard = lock_global();
        *guard = Some(Global {
            paths: paths.clone(),
            abi,
            agent,
            job: None,
            progress: Arc::new(Mutex::new(JobProgress::default())),
            runtime: runtime.clone(),
        });
    }
    json!({
        "ok": true,
        "root": paths.root().to_string_lossy(),
        "abi": abi.id(),
        "versions": SUPPORTED_VERSIONS,
        "selectedVersion": settings.selected_version,
        "ramMb": settings.ram_mb,
        "nativeLibDir": runtime.native_lib_dir,
    })
}

fn api_get_settings() -> Value {
    let Some(snap) = snapshot() else {
        return not_initialized();
    };
    let settings = Settings::load(&snap.paths.settings_file());
    json!({"ok": true, "settings": settings})
}

fn api_save_settings(json_str: &str) -> Value {
    let Some(snap) = snapshot() else {
        return not_initialized();
    };
    match serde_json::from_str::<Settings>(json_str) {
        Ok(mut settings) => {
            settings.normalize();
            match settings.save(&snap.paths.settings_file()) {
                Ok(()) => json!({"ok": true, "settings": settings}),
                Err(e) => json!({"ok": false, "error": e.to_string()}),
            }
        }
        Err(e) => json!({"ok": false, "error": format!("érvénytelen beállítás JSON: {e}")}),
    }
}

/// A WebView-ból kapott Microsoft OAuth `code` bevcélése Minecraft-tokénre
/// (MSA -> Xbox Live -> XSTS -> Minecraft), majd a profil mentése és
/// aktívvá tétele. A tokenek csak itt, a beágyazott beállításfájlban maradnak.
fn api_microsoft_login(code: &str) -> Value {
    let Some(snap) = snapshot() else {
        return not_initialized();
    };
    match microsoft::login(&snap.agent, code) {
        Ok(acc) => {
            let mut settings = Settings::load(&snap.paths.settings_file());
            let name = acc.name.clone();
            // Azonos nevű régi (offline vagy Microsoft) profilt lecseréljük,
            // hogy a név egyértelműen a Microsoft-fiókhoz tartozzon.
            settings.profiles.retain(|p| p.name != name);
            settings.profiles.push(Profile {
                name: acc.name,
                kind: "Microsoft".to_string(),
                uuid: acc.uuid,
                access_token: acc.access_token,
                refresh_token: acc.refresh_token,
                xuid: acc.xuid,
                expires_at: acc.expires_at,
            });
            settings.selected_profile = name.clone();
            match settings.save(&snap.paths.settings_file()) {
                Ok(()) => json!({
                    "ok": true,
                    "name": name,
                    "profile": settings.active_profile(),
                    "settings": settings,
                }),
                Err(e) => json!({
                    "ok": false,
                    "error": format!("A Microsoft-fiók mentése nem sikerült: {e}")
                }),
            }
        }
        Err(e) => json!({"ok": false, "error": e.to_string()}),
    }
}

/// Ha az aktív profil Microsoft-fiók és a Minecraft token lejárt (vagy 5 percen
/// belül lejár), megújítja a mentett refresh tokennel és elmenti a beállításokat.
/// Hiba esetén a JVM elindítása előtt magyar üzenetű hibát ad vissza.
fn refresh_microsoft_if_needed(
    paths: &Paths,
    agent: &ureq::Agent,
    settings: &mut Settings,
) -> std::result::Result<(), Value> {
    let active = settings.active_profile();
    if !active.is_microsoft() {
        return Ok(());
    }
    if !microsoft::needs_refresh(active.expires_at, microsoft::now_unix()) {
        return Ok(());
    }
    if active.refresh_token.trim().is_empty() {
        return Err(json!({
            "ok": false,
            "error": "A Microsoft-fiók bejelentkezése lejárt. Jelentkezz be újra a főmenüben."
        }));
    }
    log::info!("Microsoft token megújítása ({}).", active.name);
    match microsoft::refresh(agent, &active.refresh_token) {
        Ok(acc) => {
            let selected = settings.selected_profile.clone();
            if let Some(p) = settings.profiles.iter_mut().find(|p| p.name == selected) {
                p.name = acc.name.clone();
                p.kind = "Microsoft".to_string();
                p.uuid = acc.uuid;
                p.access_token = acc.access_token;
                p.refresh_token = acc.refresh_token;
                p.xuid = acc.xuid;
                p.expires_at = acc.expires_at;
            } else {
                settings.profiles.push(Profile {
                    name: acc.name.clone(),
                    kind: "Microsoft".to_string(),
                    uuid: acc.uuid,
                    access_token: acc.access_token,
                    refresh_token: acc.refresh_token,
                    xuid: acc.xuid,
                    expires_at: acc.expires_at,
                });
            }
            settings.selected_profile = acc.name;
            if let Err(e) = settings.save(&paths.settings_file()) {
                return Err(json!({
                    "ok": false,
                    "error": format!("A megújított Microsoft-munkamenet mentése nem sikerült: {e}")
                }));
            }
            Ok(())
        }
        Err(e) => Err(json!({
            "ok": false,
            "error": format!(
                "A Microsoft-munkamenet megújítása nem sikerült: {}. Jelentkezz be újra a főmenüben.",
                e.to_string().trim_end_matches('.')
            )
        })),
    }
}

fn api_check_version(version: &str) -> Value {
    let Some(snap) = snapshot() else {
        return not_initialized();
    };
    let status = install::check_version(&snap.paths, version);
    json!({"ok": true, "status": status})
}

fn api_start_install(version: &str) -> Value {
    let mut guard = lock_global();
    let Some(g) = guard.as_mut() else {
        return not_initialized();
    };
    let version = normalize_version(version);
    let progress = Arc::clone(&g.progress);
    {
        let p = progress.lock().unwrap_or_else(|e| e.into_inner());
        if p.running {
            return json!({"ok": false, "error": "Már fut egy telepítés. Szakítsd meg, vagy várd meg a végét."});
        }
    }
    let cancel = Arc::new(AtomicBool::new(false));
    {
        let mut p = progress.lock().unwrap_or_else(|e| e.into_inner());
        *p = JobProgress {
            running: true,
            total: 1000,
            detail: "Előkészítés…".to_string(),
            ..JobProgress::default()
        };
    }
    g.job = Some(JobHandle {
        cancel: Arc::clone(&cancel),
    });

    let agent = g.agent.clone();
    let paths = g.paths.clone();
    let abi = g.abi;
    let thread_version = version.clone();
    let thread_progress = Arc::clone(&progress);
    let spawned = std::thread::Builder::new()
        .name("mvp-install".to_string())
        .spawn(move || {
            run_install_job(
                agent,
                paths,
                &thread_version,
                abi,
                cancel,
                thread_progress,
            );
        });
    if let Err(e) = spawned {
        let mut p = progress.lock().unwrap_or_else(|e| e.into_inner());
        p.running = false;
        p.finished = true;
        p.error = Some(format!("nem indítható a háttérszál: {e}"));
        p.detail = "Hiba".to_string();
        return json!({"ok": false, "error": format!("nem indítható a háttérszál: {e}")});
    }
    json!({"ok": true, "started": true, "version": version})
}

fn run_install_job(
    agent: ureq::Agent,
    paths: Paths,
    version: &str,
    abi: Abi,
    cancel: Arc<AtomicBool>,
    progress: Arc<Mutex<JobProgress>>,
) {
    let progress_for_emit = Arc::clone(&progress);
    let mut emit = |event: Event| {
        let mut p = progress_for_emit.lock().unwrap_or_else(|e| e.into_inner());
        match event {
            Event::Log(msg) => p.push_log(msg),
            Event::Stage {
                done,
                total,
                detail,
                ..
            } => {
                p.done = done;
                p.total = total.max(1);
                p.detail = detail;
            }
        }
    };

    let outcome = catch_unwind(AssertUnwindSafe(|| {
        let mut reporter = Reporter::new(&mut emit, Some(&cancel));
        install::install(&agent, &paths, version, abi, &mut reporter)
    }));

    let mut p = progress.lock().unwrap_or_else(|e| e.into_inner());
    p.running = false;
    p.finished = true;
    if p.total == 0 {
        p.total = 1;
    }
    match outcome {
        Ok(Ok(summary)) => {
            p.success = true;
            p.done = p.total;
            p.detail = format!("{version} telepítve (Fabric {})", summary.fabric_loader);
            p.push_log(format!(
                "Telepítés kész: Minecraft {version} + Fabric {} ({} könyvtár, {} asset, ebből {} most letöltve).",
                summary.fabric_loader, summary.libraries, summary.assets_total, summary.assets_downloaded
            ));
            p.result = serde_json::to_value(&summary).ok();
        }
        Ok(Err(Error::Cancelled)) => {
            p.cancelled = true;
            p.error = Some("Megszakítva".to_string());
            p.detail = "Megszakítva".to_string();
            p.push_log("Telepítés megszakítva. A már letöltött fájlok megmaradnak.");
        }
        Ok(Err(e)) => {
            let msg = e.to_string();
            p.error = Some(msg.clone());
            p.detail = format!("Hiba: {msg}");
            p.push_log(format!("Hiba: {msg}"));
        }
        Err(_) => {
            p.error = Some("Váratlan belső hiba történt a telepítés közben.".to_string());
            p.detail = "Váratlan hiba".to_string();
            p.push_log("Váratlan belső hiba történt a telepítés közben.");
        }
    }
}

fn api_cancel() -> Value {
    let mut guard = lock_global();
    let Some(g) = guard.as_mut() else {
        return not_initialized();
    };
    let progress = Arc::clone(&g.progress);
    let running = {
        let p = progress.lock().unwrap_or_else(|e| e.into_inner());
        p.running
    };
    if !running {
        return json!({"ok": true, "cancelling": false});
    }
    if let Some(job) = &g.job {
        job.cancel();
    }
    {
        let mut p = progress.lock().unwrap_or_else(|e| e.into_inner());
        if p.running {
            p.detail = "Megszakítás…".to_string();
        }
    }
    json!({"ok": true, "cancelling": true})
}

fn api_poll() -> Value {
    let Some(snap) = snapshot() else {
        return not_initialized();
    };
    let mut p = snap.progress.lock().unwrap_or_else(|e| e.into_inner());
    let logs: Vec<String> = std::mem::take(&mut p.pending_logs);
    json!({
        "ok": true,
        "job": {
            "running": p.running,
            "finished": p.finished,
            "success": p.success,
            "cancelled": p.cancelled,
            "error": p.error,
            "done": p.done,
            "total": p.total,
            "detail": p.detail,
            "result": p.result,
        },
        "logs": logs,
    })
}

fn api_list_mods(version: &str) -> Value {
    let Some(snap) = snapshot() else {
        return not_initialized();
    };
    let version = normalize_version(version);
    json!({"ok": true, "version": version, "mods": mods::list_mods(&snap.paths, &version)})
}

fn api_toggle_mod(version: &str, file: &str) -> Value {
    let Some(snap) = snapshot() else {
        return not_initialized();
    };
    let version = normalize_version(version);
    match mods::toggle_mod(&snap.paths, &version, file) {
        Ok(enabled) => json!({
            "ok": true,
            "enabled": enabled,
            "mods": mods::list_mods(&snap.paths, &version),
        }),
        Err(e) => json!({"ok": false, "error": e.to_string()}),
    }
}

fn api_delete_mod(version: &str, file: &str) -> Value {
    let Some(snap) = snapshot() else {
        return not_initialized();
    };
    let version = normalize_version(version);
    match mods::delete_mod(&snap.paths, &version, file) {
        Ok(()) => json!({
            "ok": true,
            "mods": mods::list_mods(&snap.paths, &version),
        }),
        Err(e) => json!({"ok": false, "error": e.to_string()}),
    }
}

fn api_search_modrinth(query: &str, version: &str) -> Value {
    let Some(snap) = snapshot() else {
        return not_initialized();
    };
    let version = normalize_version(version);
    match modrinth::search(&snap.agent, query, &version, 20) {
        Ok(hits) => json!({"ok": true, "version": version, "hits": hits}),
        Err(e) => json!({"ok": false, "error": e.to_string()}),
    }
}

fn api_install_mod(project_id: &str, version: &str) -> Value {
    let Some(snap) = snapshot() else {
        return not_initialized();
    };
    let version = normalize_version(version);
    let mut emit = |_event: Event| {};
    let mut reporter = Reporter::new(&mut emit, None);
    match modrinth::install(&snap.agent, &snap.paths, &version, project_id, &mut reporter) {
        Ok(entry) => json!({
            "ok": true,
            "mod": entry,
            "mods": mods::list_mods(&snap.paths, &version),
        }),
        Err(e) => json!({"ok": false, "error": e.to_string()}),
    }
}

/// Az indítási tervhez tartozó Android-futtatókörnyezet. Ha a héj nem adott
/// natív könyvtárat, a Pojav renderelő réteg nélküli (régi) terv készül.
fn android_runtime(paths: &Paths, info: &AndroidRuntimeInfo) -> Option<launch::AndroidRuntime> {
    if info.native_lib_dir.trim().is_empty() {
        return None;
    }
    Some(launch::AndroidRuntime {
        native_lib_dir: info.native_lib_dir.clone(),
        lwjgl_jar: paths
            .runtime_root()
            .join("lwjgl3")
            .join("lwjgl-glfw-classes.jar")
            .to_string_lossy()
            .into_owned(),
        window_width: info.window_width,
        window_height: info.window_height,
        os_version: info.os_version.clone(),
        timezone: info.timezone.clone(),
        language: info.language.clone(),
        resolv_conf: paths.root().join("resolv.conf").to_string_lossy().into_owned(),
        gl_es_version: info.gl_es_version,
    })
}

/// Ha még nincs, ír egy alap `resolv.conf`-ot (a `-Dext.net.resolvPath`
/// hivatkozik rá; a tényleges DNS-feloldás a bionic `getaddrinfo`-ján megy).
fn ensure_resolv_conf(paths: &Paths) {
    let path = paths.root().join("resolv.conf");
    if !path.is_file() {
        let _ = std::fs::write(
            &path,
            b"nameserver 8.8.8.8\nnameserver 8.8.4.4\nnameserver 1.1.1.1\n",
        );
    }
}

fn api_prepare_launch(version: &str) -> Value {
    let Some(snap) = snapshot() else {
        return not_initialized();
    };
    let mut settings = Settings::load(&snap.paths.settings_file());
    if let Err(v) = refresh_microsoft_if_needed(&snap.paths, &snap.agent, &mut settings) {
        return v;
    }
    let result = match android_runtime(&snap.paths, &snap.runtime) {
        Some(rt) => launch::build_plan_android(&snap.paths, &settings, version, snap.abi, &rt),
        None => launch::build_plan(&snap.paths, &settings, version, snap.abi),
    };
    match result {
        Ok(plan) => json!({"ok": true, "plan": plan}),
        Err(e) => json!({"ok": false, "error": e.to_string()}),
    }
}
/// Az indítás előkészítésének eredménye: vagy azonnali hibaüzenet, vagy egy
/// kész `LaunchPlan` a napló- és állapotútvonalakkal.
enum LaunchPrep {
    Failed(Value),
    Ready {
        plan: launch::LaunchPlan,
        log_path: std::path::PathBuf,
        status_path: std::path::PathBuf,
        version: String,
    },
}

/// Az indítási terv összeállítása (szinkron): ez minden olyan hibát
/// visszaad, amit még a JVM elindítása előtt észre lehet venni.
fn prepare_launch(version: &str) -> LaunchPrep {
    let Some(snap) = snapshot() else {
        return LaunchPrep::Failed(not_initialized());
    };
    let mut settings = Settings::load(&snap.paths.settings_file());
    let version = normalize_version(version);
    if let Err(v) = refresh_microsoft_if_needed(&snap.paths, &snap.agent, &mut settings) {
        return LaunchPrep::Failed(v);
    }
    let Some(rt) = android_runtime(&snap.paths, &snap.runtime) else {
        return LaunchPrep::Failed(json!({
            "ok": false,
            "error": "Hiányzik a natív könyvtár (nativeLibraryDir) a Pojav renderelő réteghez."
        }));
    };
    if !std::path::Path::new(&rt.lwjgl_jar).is_file() {
        return LaunchPrep::Failed(json!({
            "ok": false,
            "error": format!(
                "Hiányzik az LWJGL jar ({}). Az APK assets/lwjgl3/lwjgl-glfw-classes.jar fájlját a felület másolja ki.",
                rt.lwjgl_jar
            )
        }));
    }
    ensure_resolv_conf(&snap.paths);
    let plan =
        match launch::build_plan_android(&snap.paths, &settings, &version, snap.abi, &rt) {
            Ok(plan) => plan,
            Err(e) => return LaunchPrep::Failed(json!({"ok": false, "error": e.to_string()})),
        };
    let logs_dir = snap.paths.instance_dir(&version).join("logs");
    if let Err(e) = std::fs::create_dir_all(&logs_dir) {
        return LaunchPrep::Failed(
            json!({"ok": false, "error": format!("nem hozható létre a logs könyvtár: {e}")}),
        );
    }
    let log_path = logs_dir.join("game-stdout.log");
    let status_path = logs_dir.join("game-status.json");
    game::write_status(
        &status_path,
        "starting",
        "Játék folyamat indul…",
        &version,
        &plan.main_class,
        &log_path,
    );
    log::info!(
        "játék indítása: {} ({}), napló: {}",
        version,
        plan.summary,
        log_path.display()
    );
    LaunchPrep::Ready {
        plan,
        log_path,
        status_path,
        version,
    }
}

/// A JVM tényleges elindítása és a főosztály futtatása (blokkol a játék
/// végéig). Az eredményt a status fájlba is kiírja, hogy a `GameActivity`
/// pollból lássa a `failed`/`exited` állapotot akkor is, ha a `run_game`
/// még a JVM létrehozása előtt hibázott.
fn finish_launch(
    plan: &launch::LaunchPlan,
    log_path: &std::path::Path,
    status_path: &std::path::Path,
    version: &str,
) -> Value {
    match game::run_game(plan, log_path, status_path) {
        Ok(()) => json!({
            "ok": true,
            "version": version,
            "mainClass": plan.main_class,
            "logFile": log_path.to_string_lossy(),
            "statusFile": status_path.to_string_lossy(),
            "message": "A játék folyamat befejeződött.",
        }),
        Err(e) => {
            game::write_status(
                status_path,
                "failed",
                &e,
                version,
                &plan.main_class,
                log_path,
            );
            json!({
                "ok": false,
                "error": e,
                "version": version,
                "mainClass": plan.main_class,
                "logFile": log_path.to_string_lossy(),
                "statusFile": status_path.to_string_lossy(),
            })
        }
    }
}

/// A Minecraft tényleges elindítása a `:game` folyamatban: a JVM egy külön
/// natív szálon indul, a hívás azonnal
/// visszatér, a játék végét a status fájl (`exited`/`failed`) jelzi.
///
/// Ez azért kell, mert a Pojav natív hídja (`nativeSetGrabbing`, vágólap)
/// a JVM száláról `AttachCurrentThread` + `DetachCurrentThread`-et hív a
/// Dalvik VM-en. Ha a JVM ugyanazon a Dalvik-szálon futna (a `bg.execute`
/// threaden, Java frame alatt), az ART `attempting to detach while still
/// running code` hibával abortálna.
fn launch_game_async(version: &str) -> Value {
    match prepare_launch(version) {
        LaunchPrep::Failed(v) => v,
        LaunchPrep::Ready {
            plan,
            log_path,
            status_path,
            version,
        } => {
            let log_file = log_path.to_string_lossy().to_string();
            let status_file = status_path.to_string_lossy().to_string();
            let main_class = plan.main_class.clone();
            let status_for_err = status_path.clone();
            let log_for_err = log_path.clone();
            let version_for_err = version.clone();
            let version_for_thread = version.clone();
            let spawned = std::thread::Builder::new()
                .name("mvp-jvm".to_string())
                .spawn(move || {
                    let result = finish_launch(&plan, &log_path, &status_path, &version_for_thread);
                    log::info!("játék szál vége: {result}");
                });
            match spawned {
                Ok(_) => json!({
                    "ok": true,
                    "async": true,
                    "version": version,
                    "mainClass": main_class,
                    "logFile": log_file,
                    "statusFile": status_file,
                    "message": "A játék indul…",
                }),
                Err(e) => {
                    let msg = format!("a játék szál nem indítható: {e}");
                    game::write_status(
                        &status_for_err,
                        "failed",
                        &msg,
                        &version_for_err,
                        &main_class,
                        &log_for_err,
                    );
                    json!({
                        "ok": false,
                        "error": msg,
                        "version": version_for_err,
                        "mainClass": main_class,
                        "logFile": log_file,
                        "statusFile": status_file,
                    })
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Panikbiztos JSON-borítás
// ---------------------------------------------------------------------------

fn safe_json<F: FnOnce() -> Value>(f: F) -> String {
    match catch_unwind(AssertUnwindSafe(f)) {
        Ok(value) => value.to_string(),
        Err(_) => FALLBACK_ERROR.to_string(),
    }
}

// ---------------------------------------------------------------------------
// JNI - me.gabix.mvplauncher.NativeBridge
// ---------------------------------------------------------------------------

/// `NativeBridge.nativeInit(filesDir: String, abi: String, runtimeJson: String): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_gabix_mvplauncher_NativeBridge_nativeInit<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    files_dir: JString<'local>,
    abi: JString<'local>,
    runtime_json: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let files_dir = files_dir.try_to_string(env)?;
            let abi = abi.try_to_string(env)?;
            let runtime_json = runtime_json.try_to_string(env)?;
            let out = safe_json(|| api_init(&files_dir, &abi, &runtime_json));
            JString::from_str(env, out)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

/// `NativeBridge.nativeGetSettings(): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_gabix_mvplauncher_NativeBridge_nativeGetSettings<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let out = safe_json(api_get_settings);
            JString::from_str(env, out)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

/// `NativeBridge.nativeSaveSettings(json: String): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_gabix_mvplauncher_NativeBridge_nativeSaveSettings<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    json: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let json = json.try_to_string(env)?;
            let out = safe_json(|| api_save_settings(&json));
            JString::from_str(env, out)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

/// `NativeBridge.nativeMicrosoftLogin(code: String): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_gabix_mvplauncher_NativeBridge_nativeMicrosoftLogin<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    code: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let code = code.try_to_string(env)?;
            let out = safe_json(|| api_microsoft_login(&code));
            JString::from_str(env, out)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

/// `NativeBridge.nativeCheckVersion(version: String): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_gabix_mvplauncher_NativeBridge_nativeCheckVersion<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    version: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let version = version.try_to_string(env)?;
            let out = safe_json(|| api_check_version(&version));
            JString::from_str(env, out)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

/// `NativeBridge.nativeInstall(version: String): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_gabix_mvplauncher_NativeBridge_nativeInstall<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    version: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let version = version.try_to_string(env)?;
            let out = safe_json(|| api_start_install(&version));
            JString::from_str(env, out)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

/// `NativeBridge.nativeCancel(): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_gabix_mvplauncher_NativeBridge_nativeCancel<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let out = safe_json(api_cancel);
            JString::from_str(env, out)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

/// `NativeBridge.nativePoll(): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_gabix_mvplauncher_NativeBridge_nativePoll<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let out = safe_json(api_poll);
            JString::from_str(env, out)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

/// `NativeBridge.nativeListMods(version: String): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_gabix_mvplauncher_NativeBridge_nativeListMods<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    version: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let version = version.try_to_string(env)?;
            let out = safe_json(|| api_list_mods(&version));
            JString::from_str(env, out)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

/// `NativeBridge.nativeToggleMod(version: String, file: String): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_gabix_mvplauncher_NativeBridge_nativeToggleMod<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    version: JString<'local>,
    file: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let version = version.try_to_string(env)?;
            let file = file.try_to_string(env)?;
            let out = safe_json(|| api_toggle_mod(&version, &file));
            JString::from_str(env, out)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

/// `NativeBridge.nativeDeleteMod(version: String, file: String): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_gabix_mvplauncher_NativeBridge_nativeDeleteMod<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    version: JString<'local>,
    file: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let version = version.try_to_string(env)?;
            let file = file.try_to_string(env)?;
            let out = safe_json(|| api_delete_mod(&version, &file));
            JString::from_str(env, out)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

/// `NativeBridge.nativeSearchModrinth(query: String, version: String): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_gabix_mvplauncher_NativeBridge_nativeSearchModrinth<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    query: JString<'local>,
    version: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let query = query.try_to_string(env)?;
            let version = version.try_to_string(env)?;
            let out = safe_json(|| api_search_modrinth(&query, &version));
            JString::from_str(env, out)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

/// `NativeBridge.nativeInstallMod(projectId: String, version: String): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_gabix_mvplauncher_NativeBridge_nativeInstallMod<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    project_id: JString<'local>,
    version: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let project_id = project_id.try_to_string(env)?;
            let version = version.try_to_string(env)?;
            let out = safe_json(|| api_install_mod(&project_id, &version));
            JString::from_str(env, out)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

/// `NativeBridge.nativePrepareLaunch(version: String): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_gabix_mvplauncher_NativeBridge_nativePrepareLaunch<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    version: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let version = version.try_to_string(env)?;
            let out = safe_json(|| api_prepare_launch(&version));
            JString::from_str(env, out)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}
/// `NativeBridge.nativeLaunchGame(version: String): String`
#[unsafe(no_mangle)]
pub extern "system" fn Java_me_gabix_mvplauncher_NativeBridge_nativeLaunchGame<'local>(
    mut unowned_env: EnvUnowned<'local>,
    _class: JClass<'local>,
    version: JString<'local>,
) -> JString<'local> {
    unowned_env
        .with_env(|env| -> jni::errors::Result<JString<'local>> {
            let version = version.try_to_string(env)?;
            // Aszinkron: a JVM saját natív szálon indul (lásd `launch_game_async`).
            let out = safe_json(|| launch_game_async(&version));
            JString::from_str(env, out)
        })
        .resolve::<jni::errors::ThrowRuntimeExAndDefault>()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn call(f: impl FnOnce() -> Value) -> Value {
        let text = safe_json(f);
        serde_json::from_str(&text).expect("érvényes JSON")
    }

    #[test]
    fn bridge_flow_without_network() {
        // Nem hívunk hálózatot igénylő műveletet; a telepítés megszakítva azonnal véget ér.
        let dir = tempfile::tempdir().unwrap();
        let root = dir.path().join("launcher");
        let root_str = root.to_string_lossy().to_string();

        // Inicializálás előtt értelmes hiba.
        let v = call(api_get_settings);
        assert_eq!(v["ok"], false);

        let v = call(|| api_init(&root_str, "armeabi-v7a", "{}"));
        assert_eq!(v["ok"], true, "{v}");
        assert_eq!(v["abi"], "armeabi-v7a");
        assert_eq!(v["versions"].as_array().unwrap().len(), 3);
        assert_eq!(v["selectedVersion"], "1.19.4");
        assert!(root.is_dir());

        // Alapértelmezett beállítások.
        let v = call(api_get_settings);
        assert_eq!(v["ok"], true);
        assert_eq!(v["settings"]["ramMb"], 4096);
        assert_eq!(v["settings"]["selectedVersion"], "1.19.4");

        // Mentés camelCase JSON-nal.
        let mut saved = v["settings"].clone();
        saved["selectedVersion"] = json!("1.20.1");
        saved["ramMb"] = json!(3072);
        saved["selectedProfile"] = json!("Gabix");
        saved["profiles"] = json!([{"name": "Gabix", "type": "Offline", "uuid": ""}]);
        saved["autoJoinEnabled"] = json!(true);
        saved["autoJoinAddress"] = json!("play.example.org");
        let v = call(|| api_save_settings(&saved.to_string()));
        assert_eq!(v["ok"], true, "{v}");
        assert_eq!(v["settings"]["autoJoinAddress"], "play.example.org");
        assert!(root.join("settings.json").is_file());
        let v = call(api_get_settings);
        assert_eq!(v["settings"]["ramMb"], 3072);
        assert_eq!(v["settings"]["selectedVersion"], "1.20.1");

        // Érvénytelen JSON.
        let v = call(|| api_save_settings("{nem json"));
        assert_eq!(v["ok"], false);

        // Verzió állapot: még nincs telepítve.
        let v = call(|| api_check_version("1.20.1"));
        assert_eq!(v["ok"], true);
        assert_eq!(v["status"]["installed"], false);
        assert_eq!(v["status"]["jreInstalled"], false);

        // Modok: üres lista, majd kézi mod + toggle + törlés.
        paths_mods_fixture(&root, "1.20.1");
        let v = call(|| api_list_mods("1.20.1"));
        assert_eq!(v["mods"].as_array().unwrap().len(), 1);
        assert_eq!(v["mods"][0]["file"], "sodium.jar");
        let v = call(|| api_toggle_mod("1.20.1", "sodium.jar"));
        assert_eq!(v["ok"], true);
        assert_eq!(v["enabled"], false);
        assert_eq!(v["mods"][0]["enabled"], false);
        let v = call(|| api_toggle_mod("1.20.1", "sodium.jar"));
        assert_eq!(v["enabled"], true);
        let v = call(|| api_toggle_mod("1.20.1", "../settings.json"));
        assert_eq!(v["ok"], false);
        let v = call(|| api_delete_mod("1.20.1", "sodium.jar"));
        assert_eq!(v["ok"], true);
        assert_eq!(v["mods"].as_array().unwrap().len(), 0);

        // Indítási terv: nincs telepítve → hibaüzenet.
        let v = call(|| api_prepare_launch("1.20.1"));
        assert_eq!(v["ok"], false);
        assert!(v["error"].as_str().unwrap().contains("nincs telepítve"));

        // Poll alapállapotban: nem fut feladat.
        let v = call(api_poll);
        assert_eq!(v["ok"], true);
        assert_eq!(v["job"]["running"], false);
        assert_eq!(v["job"]["finished"], false);
        assert_eq!(v["logs"].as_array().unwrap().len(), 0);

        // Megszakítás futó feladat nélkül.
        let v = call(api_cancel);
        assert_eq!(v["ok"], true);
        assert_eq!(v["cancelling"], false);

        // Microsoft-bejelentkezés üres kóddal: azonnali hiba hálózat nélkül.
        let v = call(|| api_microsoft_login("  "));
        assert_eq!(v["ok"], false);
        assert!(v["error"].as_str().unwrap_or("").contains("kód"), "{v}");

        // A Microsoft profil tokenjei túlélik a mentést és a betöltést.
        let ms = json!({
            "profiles": [{
                "name": "Steve", "type": "Microsoft",
                "uuid": "069a79f4-44e9-4726-a5be-fca90e38aaf5",
                "accessToken": "mc-token", "refreshToken": "msa-refresh",
                "xuid": "2535000000000001", "expiresAt": 1800000000i64
            }],
            "selectedProfile": "Steve",
            "ramMb": 2048,
            "selectedVersion": "1.20.1"
        });
        let v = call(|| api_save_settings(&ms.to_string()));
        assert_eq!(v["ok"], true, "{v}");
        let v = call(api_get_settings);
        let p = &v["settings"]["profiles"][0];
        assert_eq!(p["type"], "Microsoft");
        assert_eq!(p["uuid"], "069a79f4-44e9-4726-a5be-fca90e38aaf5");
        assert_eq!(p["accessToken"], "mc-token");
        assert_eq!(p["refreshToken"], "msa-refresh");
        assert_eq!(p["xuid"], "2535000000000001");
        assert_eq!(p["expiresAt"], 1800000000i64);
    }

    #[test]
    fn refresh_guard_paths() {
        let dir = tempfile::tempdir().unwrap();
        let paths = Paths::new(dir.path());
        let agent = net::agent().unwrap();
        // Offline profil: nincs teendő.
        let mut settings = Settings::default();
        assert!(refresh_microsoft_if_needed(&paths, &agent, &mut settings).is_ok());
        // Lejárt Microsoft token refresh token nélkül: érthető hiba.
        settings.profiles = vec![Profile {
            name: "Steve".into(),
            kind: "Microsoft".into(),
            expires_at: 0,
            ..Profile::default()
        }];
        settings.selected_profile = "Steve".into();
        let err = refresh_microsoft_if_needed(&paths, &agent, &mut settings).unwrap_err();
        assert!(
            err["error"].as_str().unwrap_or("").contains("Jelentkezz be újra"),
            "{err}"
        );
        // Még nem lejárt token: nincs hálózati hívás.
        settings.profiles[0].expires_at = microsoft::now_unix() + 7200;
        assert!(refresh_microsoft_if_needed(&paths, &agent, &mut settings).is_ok());
    }

    fn paths_mods_fixture(root: &std::path::Path, version: &str) {
        let paths = Paths::new(root);
        paths.ensure_instance_layout(version).unwrap();
        std::fs::write(paths.mods_dir(version).join("sodium.jar"), b"nem valodi jar").unwrap();
    }
}
