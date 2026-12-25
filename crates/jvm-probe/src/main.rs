//! Önálló JVM smoke teszt (`jvm-probe`).
//!
//! Betölti a megadott `libjvm`-et (`jvm.dll` hoston, `libjvm.so` Androidon),
//! meghívja rajta a `JNI_CreateJavaVM`-ot, kiír néhány rendszer-property-t,
//! majd opcionálisan futtat egy főosztályt (`main(String[])`).
//!
//! Ez bizonyítja, hogy a kicsomagolt JRE 17 valóban elindítható a cél
//! eszközön (hoston és Androidon is), mielőtt a launcher saját folyamatában
//! indítanánk a Minecraftot. A natív JVM-et az app folyamatában nem hívjuk:
//! egy JVM folyamatonként egyszer hozható létre, és a Minecraft leállásakor
//! az egész folyamat kilép.
//!
//! Használat:
//! ```text
//! jvm-probe [--classpath <cp>] [--opt <jvm-opció>]... <libjvm> <java_home> [főosztály [argumentumok...]]
//! ```
//!
//! Példa hoston:
//! ```text
//! jvm-probe C:\...\jdk-17\bin\server\jvm.dll C:\...\jdk-17
//! ```
//!
//! Példa Androidon (a `java_home` a kicsomagolt JRE gyökere):
//! ```text
//! jvm-probe /data/local/tmp/jre17/lib/server/libjvm.so /data/local/tmp/jre17
//! ```
//!
//! Kilépési kódok: 0 = siker, 1 = JVM / főosztály hiba, 2 = rossz argumentumok.

use std::ffi::{c_char, c_void, CStr, CString};
use std::ptr;
use std::time::Instant;

use jni_sys::{jint, jobjectArray, jsize, JavaVM, JavaVMInitArgs, JavaVMOption, JNIEnv, JNI_VERSION_1_6};

type CreateJavaVm = unsafe extern "system" fn(
    pvm: *mut *mut JavaVM,
    penv: *mut *mut c_void,
    args: *mut c_void,
) -> jint;

const USAGE: &str =
    "használat: jvm-probe [--classpath <cp>] [--opt <jvm-opció>]... <libjvm> <java_home> [főosztály [argumentumok...]]";

struct Config {
    libjvm: String,
    java_home: String,
    classpath: Option<String>,
    extra_opts: Vec<String>,
    main_class: Option<String>,
    main_args: Vec<String>,
}

fn parse_args(args: &[String]) -> Result<Config, String> {
    let mut positionals: Vec<String> = Vec::new();
    let mut classpath = None;
    let mut extra_opts = Vec::new();
    let mut main_class: Option<String> = None;
    let mut main_args: Vec<String> = Vec::new();

    let mut i = 0;
    while i < args.len() {
        let arg = &args[i];
        if main_class.is_none() && arg == "--classpath" {
            i += 1;
            let value = args.get(i).ok_or("a --classpath után érték kell")?;
            classpath = Some(value.clone());
        } else if main_class.is_none() && arg == "--opt" {
            i += 1;
            let value = args.get(i).ok_or("a --opt után érték kell")?;
            extra_opts.push(value.clone());
        } else if main_class.is_none() && (arg == "-h" || arg == "--help") {
            return Err(String::new());
        } else if positionals.len() < 2 {
            positionals.push(arg.clone());
        } else if main_class.is_none() {
            main_class = Some(arg.clone());
        } else {
            main_args.push(arg.clone());
        }
        i += 1;
    }

    if positionals.len() < 2 {
        return Err("hiányzik a <libjvm> vagy a <java_home> argumentum".to_string());
    }
    Ok(Config {
        libjvm: positionals.remove(0),
        java_home: positionals.remove(0),
        classpath,
        extra_opts,
        main_class,
        main_args,
    })
}

fn cstring(text: &str) -> Result<CString, String> {
    CString::new(text).map_err(|_| "NUL karakter az argumentumban".to_string())
}

/// Windows alatt a `jvm.dll` függőségei a `%JAVA_HOME%\bin` és a
/// `%JAVA_HOME%\bin\server` mappákban vannak; ezeket a DLL-keresési útvonal
/// elé tesszük, hogy a `LoadLibrary` megtalálja őket.
#[cfg(windows)]
fn prepare_search_path(java_home: &str) {
    let sep = ';';
    let current = std::env::var("PATH").unwrap_or_default();
    let bin = format!("{java_home}\\bin");
    let server = format!("{bin}\\server");
    let new_path = format!("{bin}{sep}{server}{sep}{current}");
    std::env::set_var("PATH", new_path);
}

#[cfg(not(windows))]
fn prepare_search_path(_java_home: &str) {}

/// A JNI függvénytábla 1.6-os nézete (a jni-sys 0.4 verziózott unionjaiból).
/// A `v1_6` unió minden legfeljebb 1.6-os JNI függvényt tartalmaz.
unsafe fn native_interface(env: *mut JNIEnv) -> jni_sys::JNINativeInterface__1_6 {
    let interface: *const jni_sys::JNINativeInterface_ = *env;
    (*interface).v1_6
}

unsafe fn check_exception(env: *mut JNIEnv, what: &str) -> Result<(), String> {
    let f = native_interface(env);
    if (f.ExceptionCheck)(env) {
        eprintln!("Java kivétel ({what}):");
        (f.ExceptionDescribe)(env);
        (f.ExceptionClear)(env);
        return Err(format!("Java kivétel: {what}"));
    }
    Ok(())
}

/// `System.getProperty(key)` a nyers JNI függvénytáblán át.
unsafe fn get_system_property(env: *mut JNIEnv, key: &str) -> Result<Option<String>, String> {
    let f = native_interface(env);
    let sys = (f.FindClass)(env, c"java/lang/System".as_ptr());
    if sys.is_null() {
        check_exception(env, "FindClass(java/lang/System)")?;
        return Err("java.lang.System nem található".to_string());
    }
    let method = (f.GetStaticMethodID)(
        env,
        sys,
        c"getProperty".as_ptr(),
        c"(Ljava/lang/String;)Ljava/lang/String;".as_ptr(),
    );
    if method.is_null() {
        check_exception(env, "System.getProperty")?;
        return Err("nincs System.getProperty".to_string());
    }
    let key_c = cstring(key)?;
    let key_j = (f.NewStringUTF)(env, key_c.as_ptr());
    if key_j.is_null() {
        check_exception(env, "NewStringUTF")?;
        return Err("nem hozható létre a property kulcsa".to_string());
    }
    let value = (f.CallStaticObjectMethod)(env, sys, method, key_j);
    check_exception(env, &format!("getProperty({key})"))?;
    if value.is_null() {
        return Ok(None);
    }
    let chars = (f.GetStringUTFChars)(env, value, ptr::null_mut());
    if chars.is_null() {
        check_exception(env, "GetStringUTFChars")?;
        return Ok(None);
    }
    let text = CStr::from_ptr(chars).to_string_lossy().into_owned();
    (f.ReleaseStringUTFChars)(env, value, chars);
    Ok(Some(text))
}

/// A megadott osztály `public static void main(String[])` metódusának futtatása.
unsafe fn run_main_class(env: *mut JNIEnv, class_name: &str, args: &[String]) -> Result<(), String> {
    let f = native_interface(env);
    let internal = cstring(&class_name.replace('.', "/"))?;
    let cls = (f.FindClass)(env, internal.as_ptr());
    if cls.is_null() {
        check_exception(env, &format!("FindClass({class_name})"))?;
        return Err(format!("nem található a fő osztály: {class_name}"));
    }
    let main_id = (f.GetStaticMethodID)(
        env,
        cls,
        c"main".as_ptr(),
        c"([Ljava/lang/String;)V".as_ptr(),
    );
    if main_id.is_null() {
        check_exception(env, "main metódus")?;
        return Err(format!(
            "nincs main([Ljava/lang/String;)V a(z) {class_name} osztályban"
        ));
    }
    let str_cls = (f.FindClass)(env, c"java/lang/String".as_ptr());
    if str_cls.is_null() {
        check_exception(env, "FindClass(java/lang/String)")?;
        return Err("java.lang.String nem található".to_string());
    }
    let arr: jobjectArray = (f.NewObjectArray)(env, args.len() as jsize, str_cls, ptr::null_mut());
    if arr.is_null() {
        check_exception(env, "NewObjectArray")?;
        return Err("nem hozható létre az argumentumtömb".to_string());
    }
    for (index, arg) in args.iter().enumerate() {
        let arg_c = cstring(arg)?;
        let arg_j = (f.NewStringUTF)(env, arg_c.as_ptr());
        if arg_j.is_null() {
            check_exception(env, "NewStringUTF")?;
            return Err("nem hozható létre az argumentum String".to_string());
        }
        (f.SetObjectArrayElement)(env, arr, index as jsize, arg_j);
    }
    println!("main indítása: {class_name} ({} argumentum)", args.len());
    let started = Instant::now();
    (f.CallStaticVoidMethod)(env, cls, main_id, arr);
    if (f.ExceptionCheck)(env) {
        eprintln!("A fő osztály kivételt dobott:");
        (f.ExceptionDescribe)(env);
        (f.ExceptionClear)(env);
        return Err(format!("{class_name}.main kivételt dobott"));
    }
    println!("{class_name}.main visszatért ({} ms)", started.elapsed().as_millis());
    Ok(())
}

fn run(cfg: &Config) -> Result<(), String> {
    let started = Instant::now();
    prepare_search_path(&cfg.java_home);

    let lib = unsafe { libloading::Library::new(&cfg.libjvm) }
        .map_err(|e| format!("nem tölthető be a libjvm ({}): {e}", cfg.libjvm))?;
    let create: CreateJavaVm = unsafe {
        *lib.get::<CreateJavaVm>(b"JNI_CreateJavaVM\0")
            .map_err(|e| format!("nincs JNI_CreateJavaVM szimbólum: {e}"))?
    };
    println!(
        "libjvm betöltve: {} ({} ms)",
        cfg.libjvm,
        started.elapsed().as_millis()
    );

    // A CString-eket a JavaVMInitArgs élettartama alatt megtartjuk.
    let mut option_strings: Vec<CString> = Vec::new();
    option_strings.push(cstring(&format!("-Djava.home={}", cfg.java_home))?);
    if let Some(cp) = &cfg.classpath {
        option_strings.push(cstring(&format!("-Djava.class.path={cp}"))?);
    }
    for opt in &cfg.extra_opts {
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
    let create_started = Instant::now();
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
    println!(
        "JNI_CreateJavaVM: ok ({} ms), vm={vm:?}, env={env_raw:?}",
        create_started.elapsed().as_millis()
    );

    let env = env_raw as *mut JNIEnv;
    let props = [
        "java.version",
        "java.vendor",
        "java.home",
        "java.vm.name",
        "os.name",
        "os.arch",
        "java.class.path",
    ];
    let mut prop_error: Option<String> = None;
    for key in props {
        match unsafe { get_system_property(env, key) } {
            Ok(Some(value)) => println!("{key} = {value}"),
            Ok(None) => println!("{key} = <nincs>"),
            Err(e) => {
                println!("{key} = <hiba: {e}>");
                prop_error = Some(e);
            }
        }
    }

    let main_result = match &cfg.main_class {
        Some(class_name) => unsafe { run_main_class(env, class_name, &cfg.main_args) },
        None => Ok(()),
    };

    let destroy_rc = unsafe {
        let interface: *const jni_sys::JNIInvokeInterface_ = *vm;
        let destroy = (*interface).v1_1.DestroyJavaVM;
        destroy(vm)
    };
    println!("DestroyJavaVM: rc={destroy_rc}");
    drop(lib);

    if let Some(err) = prop_error {
        return Err(err);
    }
    main_result
}

fn main() {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let cfg = match parse_args(&args) {
        Ok(cfg) => cfg,
        Err(msg) => {
            if !msg.is_empty() {
                eprintln!("jvm-probe: {msg}");
            }
            eprintln!("{USAGE}");
            std::process::exit(2);
        }
    };
    if let Err(e) = run(&cfg) {
        eprintln!("jvm-probe: {e}");
        std::process::exit(1);
    }
}
