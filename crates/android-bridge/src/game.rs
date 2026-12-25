//! A játékfolyamat (`:game`) JVM-indítása.
//!
//! A `launch::LaunchPlan`-ból összeállított JVM-opciókkal betölti a
//! kicsomagolt JRE `libjvm`-ét, `JNI_CreateJavaVM`-mal létrehozza a JVM-et,
//! majd meghívja a főosztály `main(String[])` metódusát. A Java stdout/stderr
//! a játék instance `logs/game-stdout.log` fájljába kerül (`dup2`), a
//! folyamat állapota pedig a `logs/game-status.json`-ba.
//!
//! Egy JVM folyamatonként egyszer hozható létre, ezért ez a kód kizárólag a
//! külön `:game` folyamatban fut (a `GameActivity` hívja). A `:game` folyamat
//! a JVM-mel együtt egyszerűen kilőhető a „Kilépés” gombbal.

use jni_sys::{
    jint, jobject, jobjectArray, jsize, JNIEnv, JavaVM, JavaVMInitArgs, JavaVMOption,
    JNI_VERSION_1_6,
};
use launcher_core::launch::LaunchPlan;
use serde_json::json;
use std::ffi::{c_char, c_void, CStr, CString};
use std::fs;
use std::path::Path;
use std::ptr;

type CreateJavaVm = unsafe extern "system" fn(
    pvm: *mut *mut JavaVM,
    penv: *mut *mut c_void,
    args: *mut c_void,
) -> jint;

/// Másodpercekben megadott időpont óta eltelt ezredmásodpercek (a `updatedAt`-hez).
pub fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

/// A `game-status.json` beírása (a `GameActivity` ezt pollozza).
pub fn write_status(
    status_path: &Path,
    state: &str,
    message: &str,
    version: &str,
    main_class: &str,
    log_path: &Path,
) -> serde_json::Value {
    let value = json!({
        "state": state,
        "message": message,
        "version": version,
        "mainClass": main_class,
        "logFile": log_path.to_string_lossy(),
        "updatedAt": now_ms(),
    });
    if let Some(parent) = status_path.parent() {
        let _ = fs::create_dir_all(parent);
    }
    let _ = fs::write(status_path, value.to_string());
    value
}

/// A `launch::build_plan` JVM-argumentumaiból a `JNI_CreateJavaVM` által
/// elfogadott opciólista. A `-cp` / `-classpath` párt `-Djava.class.path=`
/// opcióvá alakítja (a JNI indítási API nem ismeri a `-cp` kapcsolót), és
/// ha nincs megadva, hozzáadja a `-Djava.home=` opciót.
pub fn jvm_options(jvm_args: &[String], java_home: &str) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let mut has_java_home = false;
    let mut i = 0;
    while i < jvm_args.len() {
        let arg = &jvm_args[i];
        if arg == "-cp" || arg == "-classpath" {
            if let Some(value) = jvm_args.get(i + 1) {
                out.push(format!("-Djava.class.path={value}"));
                i += 2;
                continue;
            }
        } else if arg.starts_with("-Djava.home=") {
            has_java_home = true;
        }
        out.push(arg.clone());
        i += 1;
    }
    if !has_java_home && !java_home.is_empty() {
        out.insert(0, format!("-Djava.home={java_home}"));
    }
    out
}

/// A Java `System.out` / `System.err` átirányítása a naplófájlba (`dup2`).
/// A JVM a folyamat indulásakor örökli az 1-es és 2-es fájleírót.
#[cfg(unix)]
fn redirect_output(log_path: &Path) -> Result<(), String> {
    use std::os::fd::AsRawFd;
    let file = fs::OpenOptions::new()
        .create(true)
        .write(true)
        .truncate(true)
        .open(log_path)
        .map_err(|e| format!("nem hozható létre a napló ({}): {e}", log_path.display()))?;
    let fd = file.as_raw_fd();
    let rc1 = unsafe { libc::dup2(fd, 1) };
    let rc2 = unsafe { libc::dup2(fd, 2) };
    if rc1 < 0 || rc2 < 0 {
        return Err("nem irányítható át a JVM kimenete a naplófájlba".to_string());
    }
    Ok(())
}

#[cfg(not(unix))]
fn redirect_output(_log_path: &Path) -> Result<(), String> {
    Ok(())
}

fn cstring(text: &str) -> Result<CString, String> {
    CString::new(text).map_err(|_| "NUL karakter az argumentumban".to_string())
}

/// A JNI függvénytábla 1.6-os nézete (a `jni-sys` 0.4 verziózott uniójaiból).
unsafe fn native_interface(env: *mut JNIEnv) -> jni_sys::JNINativeInterface__1_6 {
    let interface: *const jni_sys::JNINativeInterface_ = *env;
    (*interface).v1_6
}

/// Felfüggesztett Java kivétel leírása, levétele és szöveges összefoglalása.
unsafe fn take_exception(env: *mut JNIEnv, what: &str) -> Option<String> {
    let f = native_interface(env);
    if !(f.ExceptionCheck)(env) {
        return None;
    }
    // A stack trace a stderr-re megy, ami a naplófájlba van átirányítva.
    (f.ExceptionDescribe)(env);
    let ex: jobject = (f.ExceptionOccurred)(env);
    let mut summary = String::new();
    if !ex.is_null() {
        let cls = (f.GetObjectClass)(env, ex);
        if !cls.is_null() {
            let to_string = (f.GetMethodID)(
                env,
                cls,
                c"toString".as_ptr(),
                c"()Ljava/lang/String;".as_ptr(),
            );
            if !to_string.is_null() {
                let text = (f.CallObjectMethod)(env, ex, to_string);
                if (f.ExceptionCheck)(env) {
                    (f.ExceptionClear)(env);
                } else if !text.is_null() {
                    let chars = (f.GetStringUTFChars)(env, text, ptr::null_mut());
                    if !chars.is_null() {
                        summary = CStr::from_ptr(chars).to_string_lossy().into_owned();
                        (f.ReleaseStringUTFChars)(env, text, chars);
                    }
                }
            }
        }
    }
    (f.ExceptionClear)(env);
    if summary.is_empty() {
        Some(format!("Java kivétel: {what}"))
    } else {
        Some(summary)
    }
}

/// Egy JVM-opciólista futtatása: `JNI_CreateJavaVM`, majd `main`.
struct JvmRunResult {
    /// `true`, ha a `main` hiba nélkül visszatért.
    returned: bool,
    /// A Java kivétel szöveges leírása, ha a `main` kivételt dobott.
    exception: Option<String>,
}

unsafe fn create_vm(
    lib: &libloading::Library,
    options: &[String],
) -> Result<(*mut JavaVM, *mut JNIEnv), String> {
    let create: CreateJavaVm = unsafe {
        *lib.get::<CreateJavaVm>(b"JNI_CreateJavaVM\0")
            .map_err(|e| format!("nincs JNI_CreateJavaVM szimbólum: {e}"))?
    };

    // A CString-eket a JavaVMInitArgs élettartama alatt megtartjuk.
    let mut option_strings: Vec<CString> = Vec::with_capacity(options.len());
    for opt in options {
        option_strings.push(cstring(opt)?);
    }
    let mut vm_options: Vec<JavaVMOption> = option_strings
        .iter()
        .map(|s| JavaVMOption {
            optionString: s.as_ptr() as *mut c_char,
            extraInfo: ptr::null_mut(),
        })
        .collect();
    let mut init_args = JavaVMInitArgs {
        version: JNI_VERSION_1_6,
        nOptions: vm_options.len() as jint,
        options: vm_options.as_mut_ptr(),
        ignoreUnrecognized: false,
    };

    let mut vm: *mut JavaVM = ptr::null_mut();
    let mut env_raw: *mut c_void = ptr::null_mut();
    let rc = unsafe {
        create(
            &mut vm,
            &mut env_raw,
            &mut init_args as *mut JavaVMInitArgs as *mut c_void,
        )
    };
    if rc != 0 || vm.is_null() || env_raw.is_null() {
        return Err(format!("JNI_CreateJavaVM sikertelen (rc={rc})"));
    }
    Ok((vm, env_raw as *mut JNIEnv))
}

unsafe fn invoke_main(env: *mut JNIEnv, main_class: &str, args: &[String]) -> JvmRunResult {
    let f = native_interface(env);
    let internal = match cstring(&main_class.replace('.', "/")) {
        Ok(s) => s,
        Err(e) => {
            return JvmRunResult {
                returned: false,
                exception: Some(e),
            };
        }
    };
    let cls = (f.FindClass)(env, internal.as_ptr());
    if cls.is_null() {
        return JvmRunResult {
            returned: false,
            exception: take_exception(env, &format!("FindClass({main_class})"))
                .or_else(|| Some(format!("nem található a fő osztály: {main_class}"))),
        };
    }
    let main_id = (f.GetStaticMethodID)(
        env,
        cls,
        c"main".as_ptr(),
        c"([Ljava/lang/String;)V".as_ptr(),
    );
    if main_id.is_null() {
        return JvmRunResult {
            returned: false,
            exception: take_exception(env, "main metódus").or_else(|| {
                Some(format!(
                    "nincs main([Ljava/lang/String;)V a(z) {main_class} osztályban"
                ))
            }),
        };
    }
    let str_cls = (f.FindClass)(env, c"java/lang/String".as_ptr());
    if str_cls.is_null() {
        return JvmRunResult {
            returned: false,
            exception: take_exception(env, "FindClass(java/lang/String)")
                .or_else(|| Some("java.lang.String nem található".to_string())),
        };
    }
    let arr: jobjectArray =
        (f.NewObjectArray)(env, args.len() as jsize, str_cls, ptr::null_mut());
    if arr.is_null() {
        return JvmRunResult {
            returned: false,
            exception: take_exception(env, "NewObjectArray")
                .or_else(|| Some("nem hozható létre az argumentumtömb".to_string())),
        };
    }
    for (index, arg) in args.iter().enumerate() {
        let arg_c = match cstring(arg) {
            Ok(s) => s,
            Err(e) => {
                return JvmRunResult {
                    returned: false,
                    exception: Some(e),
                };
            }
        };
        let arg_j = (f.NewStringUTF)(env, arg_c.as_ptr());
        if arg_j.is_null() {
            return JvmRunResult {
                returned: false,
                exception: take_exception(env, "NewStringUTF")
                    .or_else(|| Some("nem hozható létre az argumentum String".to_string())),
            };
        }
        (f.SetObjectArrayElement)(env, arr, index as jsize, arg_j);
    }

    (f.CallStaticVoidMethod)(env, cls, main_id, arr);
    match take_exception(env, &format!("{main_class}.main")) {
        Some(exception) => JvmRunResult {
            returned: false,
            exception: Some(exception),
        },
        None => JvmRunResult {
            returned: true,
            exception: None,
        },
    }
}

/// Egy natív könyvtár betöltése globális szimbólumokkal (`dlopen`).
#[cfg(unix)]
fn dlopen_global(path: &Path) -> Result<*mut c_void, String> {
    use std::os::unix::ffi::OsStrExt;
    let c = CString::new(path.as_os_str().as_bytes())
        .map_err(|_| "NUL karakter az útvonalban".to_string())?;
    let handle = unsafe { libc::dlopen(c.as_ptr(), libc::RTLD_NOW | libc::RTLD_GLOBAL) };
    if handle.is_null() {
        let err = unsafe {
            let p = libc::dlerror();
            if p.is_null() {
                "ismeretlen dlopen hiba".to_string()
            } else {
                CStr::from_ptr(p).to_string_lossy().into_owned()
            }
        };
        Err(err)
    } else {
        Ok(handle)
    }
}

/// A JRE `lib/` könyvtárában lévő natív könyvtárak előtöltése a JVM
/// létrehozása előtt.
///
/// Androidon az app a saját linker-névterében fut, és a `libjvm.so`-t
/// `dlopen`-nal, abszolút útvonallal töltjük be: az így betöltött
/// könyvtárak `DT_NEEDED` függőségeit (pl. `libnio.so` → `libnet.so`) a
/// linker csak a névtérben már betöltött könyvtárak között keresi, a JRE
/// `lib/` mappájában nem. Ezért függőségi sorrendben (iteratív módon, amíg
/// van újabb betölthető) `dlopen`-nal betöltjük őket; a betöltött könyvtárak
/// a folyamat végéig a memóriában maradnak (nem `dlclose`-oljuk őket).
/// A grafikus/AWT könyvtárakat kihagyjuk: azok X11-függőségeik miatt
/// Androidon úgysem tölthetők be, és a játékhoz sem kellenek.
#[cfg(unix)]
fn preload_jre_libs(jre_home: &Path) -> (usize, Vec<String>) {
    const SKIP: &[&str] = &[
        "libjsig.so",
        "libjawt.so",
        "libawt.so",
        "libawt_headless.so",
        "libawt_xawt.so",
        "libfontmanager.so",
        "libfreetype.so",
        "liblcms.so",
        "libjavajpeg.so",
        "libmlib_image.so",
    ];
    let lib_dir = jre_home.join("lib");
    // A libjvm.so a lib/server alkönyvtárban van, és több JRE könyvtárnak is
    // függősége (libjava.so, libnet.so, libverify.so, libzip.so…): ezért
    // először globálisan betöltjük, hogy a linker megtalálja őket.
    let jvm_path = lib_dir.join("server").join("libjvm.so");
    if jvm_path.is_file() {
        let _ = dlopen_global(&jvm_path);
    }
    let mut pending: Vec<(std::path::PathBuf, String)> = match fs::read_dir(&lib_dir) {
        Ok(entries) => entries
            .filter_map(|e| e.ok().map(|e| e.path()))
            .filter(|p| {
                p.file_name()
                    .and_then(|n| n.to_str())
                    .map(|n| n.ends_with(".so") && !SKIP.contains(&n))
                    .unwrap_or(false)
            })
            .map(|p| (p, String::new()))
            .collect(),
        Err(_) => return (0, Vec::new()),
    };
    pending.sort_by(|a, b| a.0.cmp(&b.0));

    let mut loaded = 0usize;
    // Iteratív betöltés: amíg egy körben sikerül valamit betölteni, újrapróbáljuk.
    loop {
        let mut progressed = false;
        let mut next = Vec::with_capacity(pending.len());
        for (path, _prev) in pending {
            match dlopen_global(&path) {
                Ok(_handle) => {
                    // A handle-t szándékosan nem zárjuk be: a könyvtár a folyamat
                    // végéig betöltve marad.
                    loaded += 1;
                    progressed = true;
                }
                Err(err) => next.push((path, err)),
            }
        }
        pending = next;
        if !progressed || pending.is_empty() {
            break;
        }
    }
    let failed = pending
        .iter()
        .map(|(p, err)| {
            let name = p
                .file_name()
                .and_then(|n| n.to_str())
                .unwrap_or("?")
                .to_string();
            format!("{name}: {err}")
        })
        .collect();
    (loaded, failed)
}

#[cfg(not(unix))]
fn preload_jre_libs(_jre_home: &Path) -> (usize, Vec<String>) {
    (0, Vec::new())
}

/// `-Dkulcs=érték` opció értéke a JVM-argumentumokból.
fn jvm_arg_value<'a>(jvm_args: &'a [String], key: &str) -> Option<&'a str> {
    let prefix = format!("-D{key}=");
    jvm_args.iter().find_map(|a| a.strip_prefix(&prefix))
}

/// A Pojav-féle renderelő réteg (LWJGL + GLFW stub + GL4ES + OpenAL)
/// környezeti változóinak beállítása és a grafikus/hang könyvtárak
/// előtöltése a JVM létrehozása előtt.
///
/// A `libpojavexec.so` `egl_bridge.c` / `gl_bridge.c` a JVM-en belül, a GLFW
/// indításakor olvassa ezeket (`POJAV_RENDERER`, `LIBGL_ES`, `FORCE_VSYNC`),
/// ezért itt, a `JNI_CreateJavaVM` előtt kell beállítani őket.
#[cfg(unix)]
fn setup_pojav_runtime(plan: &LaunchPlan) {
    let Some(native_dir) = jvm_arg_value(&plan.jvm_args, "org.lwjgl.librarypath") else {
        log::warn!("nincs -Dorg.lwjgl.librarypath: a Pojav renderelő réteg kihagyva");
        return;
    };
    let native_dir = native_dir.trim_end_matches('/').to_string();

    // Pojav: openglesN → GL4ES. A GLES-verziót a készülék tudása adja: MC
    // 1.17+ OpenGL 3.2 → EGL OpenGL ES 3, de GLES2-only eszközön (pl. régi
    // emulátor) a GLES3 kontextus `EGL_BAD_CONFIG`-tal elbukna.
    let gl_es = jvm_arg_value(&plan.jvm_args, "mvp.glEsVersion").unwrap_or("3");
    let (renderer, gl_es_env) = if gl_es == "2" {
        ("opengles2", "2")
    } else {
        ("opengles3", "3")
    };
    std::env::set_var("POJAV_RENDERER", renderer);
    std::env::set_var("LIBGL_ES", gl_es_env);
    // A pojavInitOpenGL `strcmp(getenv("FORCE_VSYNC"), "true")`-t hív, tehát
    // az érték nem lehet NULL.
    std::env::set_var("FORCE_VSYNC", "false");
    std::env::set_var("LIBGL_MIPMAP", "3");
    std::env::set_var("LIBGL_NOERROR", "1");
    std::env::set_var("LIBGL_NOINTOVLHACK", "1");
    std::env::set_var("LIBGL_NORMALIZE", "1");
    std::env::set_var("POJAV_EMUI_ITERATOR_MITIGATE", "1");
    std::env::set_var("POJAV_NATIVEDIR", &native_dir);
    std::env::set_var("JAVA_HOME", &plan.java_home);
    std::env::set_var("HOME", &plan.game_dir);
    let tmp = jvm_arg_value(&plan.jvm_args, "java.io.tmpdir").unwrap_or(&plan.game_dir);
    std::env::set_var("TMPDIR", tmp);
    let jre_lib = Path::new(&plan.java_home).join("lib");
    let ld_library_path = format!("{native_dir}:{}", jre_lib.display());
    std::env::set_var("LD_LIBRARY_PATH", &ld_library_path);
    log::info!(
        "Pojav runtime: renderer={renderer}, LIBGL_ES={gl_es_env}, native_dir={native_dir}, LD_LIBRARY_PATH={ld_library_path}"
    );

    // Pojav a JVM előtt dlopen-olja a GL4ES-t és az OpenAL-t (a GL4ES-t a
    // LWJGL később ugyanígy, név szerint tölti be).
    for name in ["libgl4es_114.so", "libopenal.so"] {
        let path = Path::new(&native_dir).join(name);
        match dlopen_global(&path) {
            Ok(_) => log::info!("előtöltve: {name}"),
            Err(e) => log::warn!("nem tölthető be {}: {e}", path.display()),
        }
    }
}

#[cfg(not(unix))]
fn setup_pojav_runtime(_plan: &LaunchPlan) {}

/// A teljes játékindítás: a JVM létrehozása és a főosztály futtatása a
/// `LaunchPlan` alapján. A `status_path` fájlba írja az állapotváltozásokat.
pub fn run_game(plan: &LaunchPlan, log_path: &Path, status_path: &Path) -> Result<(), String> {
    write_status(
        status_path,
        "starting",
        "JVM indítása…",
        &plan.version,
        &plan.main_class,
        log_path,
    );
    redirect_output(log_path)?;

    // A folyamat munkakönyvtára az instance könyvtár legyen: Androidon a cwd
    // alapból "/", és a Java `user.dir` tulajdonságot a JVM a valódi cwd-ből
    // állítja be (a -Duser.dir opciót felülírja). A log4j relatív útvonalai
    // (logs/latest.log) így az instance `logs/` mappájába kerülnek.
    if let Err(e) = std::env::set_current_dir(&plan.game_dir) {
        log::warn!(
            "nem váltható a munkakönyvtár ({}): {e}",
            plan.game_dir
        );
    }

    setup_pojav_runtime(plan);

    let (preloaded, preload_failed) = preload_jre_libs(Path::new(&plan.java_home));
    log::info!(
        "JRE natív könyvtárak előtöltve: {}/{} (sikertelen: {})",
        preloaded,
        preloaded + preload_failed.len(),
        preload_failed.join(", ")
    );

    let options = jvm_options(&plan.jvm_args, &plan.java_home);
    log::info!(
        "JVM indítása: {} ({} opció, {}MB) főosztály: {}",
        plan.jvm_library,
        options.len(),
        plan.memory_mb,
        plan.main_class
    );

    let lib = unsafe { libloading::Library::new(&plan.jvm_library) }
        .map_err(|e| format!("nem tölthető be a libjvm ({}): {e}", plan.jvm_library))?;

    let started = std::time::Instant::now();
    let (vm, env) = unsafe { create_vm(&lib, &options) }
        .map_err(|e| format!("{e} (opciók: {})", options.join(" ")))?;
    log::info!("JNI_CreateJavaVM ok ({} ms)", started.elapsed().as_millis());
    write_status(
        status_path,
        "running",
        "JVM elindult, Fabric/Minecraft főosztály futtatása…",
        &plan.version,
        &plan.main_class,
        log_path,
    );

    let result = unsafe { invoke_main(env, &plan.main_class, &plan.game_args) };

    let destroy_rc = unsafe {
        let interface: *const jni_sys::JNIInvokeInterface_ = *vm;
        let destroy = (*interface).v1_1.DestroyJavaVM;
        destroy(vm)
    };
    drop(lib);

    match result.exception {
        Some(exception) => {
            write_status(
                status_path,
                "failed",
                &exception,
                &plan.version,
                &plan.main_class,
                log_path,
            );
            Err(exception)
        }
        None => {
            write_status(
                status_path,
                "exited",
                &format!(
                    "A játék folyamat befejeződött ({}; DestroyJavaVM rc={destroy_rc}).",
                    if result.returned { "main visszatért" } else { "váratlan állapot" }
                ),
                &plan.version,
                &plan.main_class,
                log_path,
            );
            Ok(())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn jvm_options_converts_classpath_and_adds_java_home() {
        let args: Vec<String> = vec![
            "-Xmx2048M".into(),
            "-Djava.library.path=/natives".into(),
            "-cp".into(),
            "/a.jar:/b.jar".into(),
            "-DFabricMcEmu= net.minecraft.client.main.Main ".into(),
        ];
        let opts = jvm_options(&args, "/files/runtime/jre17");
        assert_eq!(opts[0], "-Djava.home=/files/runtime/jre17");
        assert!(opts.contains(&"-Xmx2048M".to_string()));
        assert!(opts.contains(&"-Djava.library.path=/natives".to_string()));
        assert!(opts.contains(&"-Djava.class.path=/a.jar:/b.jar".to_string()));
        assert!(!opts.iter().any(|o| o == "-cp" || o == "/a.jar:/b.jar"));
        assert!(opts.iter().any(|o| o.starts_with("-DFabricMcEmu=")));
        // Meglévő java.home-ot nem dupláz.
        let again = jvm_options(&opts, "/más");
        assert_eq!(again.iter().filter(|o| o.starts_with("-Djava.home=")).count(), 1);
        // -classpath forma is működik.
        let alt = jvm_options(
            &["-classpath".to_string(), "/x.jar".to_string()],
            "/j",
        );
        assert!(alt.contains(&"-Djava.class.path=/x.jar".to_string()));
    }
}
