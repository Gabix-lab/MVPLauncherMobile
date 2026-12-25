# MVP Launcher mobil (Android · Rust)

Valódi Minecraft **Java Edition** launcher Androidra. A teljes launcher-logika
Rustban van (`launcher-core`), az Android UI vékony Kotlin héj (framework
osztályok, nincs AndroidX), és a kettőt egy JNI híd (`android-bridge`) köti össze.

- **Csomagnév:** `me.gabix.mvplauncher`
- **Támogatott verziók:** 1.19.4 (alap), 1.20, 1.20.1 — Fabric loaderrel
- **ABI-k:** `armeabi-v7a`, `arm64-v8a`, `x86_64`
- **minSdk 26 / targetSdk 34**, AGP 8.4.2, Gradle 8.6, Kotlin 1.9.24

## Állapot

| Mérföldkő | Tartalom | Állapot |
|---|---|---|
| **M1** | Rust mag + Android UI + teljes telepítés (Minecraft + Fabric + JRE 17) + indítási terv + Modrinth modkezelés + JVM smoke teszt | kész |
| **M2** | A Minecraft tényleges indítása és renderelése a telefonon (Pojav komponensek) | kész: JVM + Fabric loader a `:game` folyamatban, **valódi renderelés** (LWJGL + GLFW stub + GL4ES + OpenAL), fekvő nézet, érintéses és hardver billentyűzetes input, világba lépés, képernyős vezérlő |

Az M2 1. lépésével a „Kiválasztott verzió indítása” gomb már **valóban
elindítja a Fabric loadert és a Minecraft `main`-jét** egy külön `:game`
folyamatban (JVM + Minecraft log4j, mixin, Fabric betöltés a
`logs/latest.log`-ba). Az M2 2. lépésével a játék **ki is rajzolódik**: a
Pojav-féle LWJGL/GLFW stub + GL4ES + OpenAL réteg a `SurfaceView` felületére
rendereli a Minecraftot, a hang OpenSL-en indul. Az M2 3. lépésével a
játékablak **fekvő tájolású**, és a világba is be lehet lépni: a menük
koppintással, a játékban húzással nézel, koppintással ütsz, Back = ESC,
a hardver billentyűzet pedig a chatbe és a mozgáshoz is megy. A játékban
(címképernyőn és a világban is) PojavLauncher-szerű, áttetsző képernyős
vezérlő jelenik meg (30% fekete, keret nélküli gombok fehér felirattal,
minden gomb mindig látható): bal felül DEBUG / CHAT / KEYBOARD /
TAB, alatta 3RD, fent középen a fogaskerék (⚙, a jobb oldali menüpanelt
nyitja: Log output, Send custom keycode, Quick settings, Custom controls),
jobb felül MOUSE (emulált egér), bal lent 3×3-as D-pad (PRI, ▲, SEC / ◀, ◇ SNEAK, ▶ / GUI, ▼, INV), jobb
lent JUMP (⬛ glyph). Külön slotgombok nincsenek: a hotbarra koppintva lehet slotot
váltani. A **KEYBOARD** gomb a képernyő-billentyűzetet nyitja; a beírt szöveg
egy nagy, olvasható sávban látszik a képernyő tetején (a játék mérete nem
változik). A MOUSE gombbal bekapcsolható az **emulált egér** (touchpad +
kurzornyíl menükben, koppintás = bal klikk, hosszú nyomás = bal gomb tartva,
két ujj = jobb klikk, három ujj = overlay).
A MENU overlayben a képernyős gombok kikapcsolhatók (PC mód: nyomvatartós bal
klikk + húzásos nézés), az overlay F10/ Menu billentyűvel is nyitható. Az „Indítási
terv megjelenítése” gomb külön mutatja a kiszámolt indítási tervet (classpath,
JVM- és játék-argumentumok, főosztály).

## Amit az M1 tud

- **Játék fül:** a három verzió állapota (telepítve / JRE kész / hiányzik),
  telepítés folyamatjelzővel és megszakítással, indítási terv, és a **FIÓKOK**
  szekció (offline és Microsoft-fiókok listája: váltás, hozzáadás, átnevezés,
  törlés).
- **Telepítés:** Mojang manifest → verzió JSON → kliens jar + könyvtárak
  (SHA-1 ellenőrzéssel) → asset index és assetek (4 szálon, `.part` fájlokkal,
  újrapróbálással) → Fabric meta + loader profil → JRE 17 (Pojav archívum,
  `lzma` + `tar`) → instance könyvtárak.
- **Modok fül:** Modrinth keresés (a kiválasztott verzióra szűrve), telepítés
  a `mods/` mappába, modok listája méret/verzió metaadattal (`fabric.mod.json`),
  ki-/bekapcsolás (`mods/` ↔ `mods-disabled/`), törlés.
- **Beállítások:** RAM (512 MB – az eszköz teljes memóriája, 256 MB-os lépés),
  auto-join szerver, mentés a `files/settings.json`-be (a desktop
  `settings.json`-nal kompatibilis, camelCase kulcsokkal).
  Az auto-join (`--quickPlayMultiplayer`) csak 1.20-on és 1.20.1-en érvényes;
  1.19.4-en az indítási terv figyelmeztetést ír.
- **Napló fül:** a telepítés és a natív hívások folyamatos naplója
  (max. 500 sor).

## Architektúra

```
MVPLauncherMobile/            # a repó gyökere
├─ Cargo.toml                  # workspace: launcher-core, android-bridge, jvm-probe
├─ build-android.ps1           # Rust (cargo-ndk) + Gradle → app-debug.apk
├─ release-android.ps1         # kiadás: build + git tag + GitHub Release (APK)
├─ crates/
│  ├─ launcher-core/           # platform-független mag (hoston tesztelhető)
│  │   ├─ settings.rs          # beállítások, atomikus mentés
│  │   ├─ version.rs           # Mojang manifest, verzió JSON, szabályok, argumentumok
│  │   ├─ fabric.rs            # Fabric meta, loader kiválasztás, profil JSON
│  │   ├─ net.rs               # ureq + rustls (ring), streamelt letöltés SHA-1-gyel
│  │   ├─ java.rs              # JRE 17 letöltése és kicsomagolása
│  │   ├─ install.rs           # teljes telepítési folyamat (0..1000 progress)
│  │   ├─ launch.rs            # indítási terv (classpath, JVM/játék argumentumok)
│  │   ├─ microsoft.rs         # Microsoft-fiók tokenlánc (MSA → Xbox Live → XSTS → Minecraft)
│  │   ├─ mods.rs              # modok listázása, ki-/bekapcsolás, törlés
│  │   ├─ modrinth.rs          # Modrinth keresés és mod telepítés
│  │   └─ examples/            # net_probe, jre_probe (valós hálózati/JRE próbák)
│  ├─ android-bridge/          # cdylib: JNI exportok + események/állapot
│  └─ jvm-probe/               # önálló bináris: libjvm betöltése + JVM indítása
└─ android/                    # Gradle projekt (Kotlin héj)
   └─ app/src/main/
      ├─ AndroidManifest.xml
      └─ java/
         ├─ me/gabix/mvplauncher/
         │  ├─ NativeBridge.kt    # 14 natív metódus JSON-burkolóval
         │  ├─ MainActivity.kt    # a teljes UI (4 fül)
         │  ├─ GameActivity.kt    # a :game folyamat játék képernyője + input
         │  ├─ MicrosoftLoginActivity.kt  # login.live.com WebView (Microsoft-fiók)
         │  └─ TouchControlsView.kt  # képernyős vezérlőgombok + emulált egér kurzor
         └─ org/lwjgl/glfw/
            └─ CallbackBridge.java  # Dalvik oldali híd a Pojav natív kódjához
```

Minden logika Rustban van; a Kotlin réteg csak a UI-t, a 500 ms-os állapotlekérdezést
és a JSON-ok megjelenítését végzi. A launcher hívásai egyetlen `bg` szálon futnak;
a játék `GameActivity`-je külön `:game` folyamatban él. A JVM-et nem a Java szál
indítja, hanem egy natív szál (`mvp-jvm`), és a `nativeLaunchGame` azonnal
visszatér; a játék végét a `GameActivity` a status-fájlból látja (lásd lent).

### JNI szimbólumok

A `NativeBridge` a `me.gabix.mvplauncher` csomagban van, ezért a JVM a
`Java_me_gabix_mvplauncher_NativeBridge_<metódus>` neveken keresi a natív
függvényeket (a pontok `_`-re kódolódnak). A 15 exportált függvény:

```
nativeInit            nativeGetSettings     nativeSaveSettings
nativeMicrosoftLogin  nativeCheckVersion    nativeInstall
nativeCancel          nativePoll            nativeListMods
nativeToggleMod       nativeDeleteMod       nativeSearchModrinth
nativeInstallMod      nativePrepareLaunch   nativeLaunchGame
```

Ha a csomagnév változik, a `crates/android-bridge/src/lib.rs` függvényneveit
és az app `namespace`/`applicationId` értékét is át kell írni, különben a JVM
`No implementation found` hibát ír a logba.

## Build

Szükséges: Rust (toolchain), Android SDK + NDK, JDK 17, `cargo-ndk`.

A repó gyökeréből:

```powershell
pwsh -File .\build-android.ps1            # Rust híd (3 ABI) + Gradle APK
pwsh -File .\build-android.ps1 -SkipRust  # csak a Kotlin/APK újraépítése
pwsh -File .\release-android.ps1 -Version 0.0.2 -SkipRust  # kiadás (git tag + GitHub Release)
```

A script a `cargo ndk`-val legyártja a
`android/app/src/main/jniLibs/<abi>/libandroid_bridge.so` fájlokat, majd
`gradlew assembleDebug`-del elkészíti a

```
android/app/build/outputs/apk/debug/app-debug.apk
```

APK-t. Telepítés és indítás:

```powershell
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n me.gabix.mvplauncher/.MainActivity
```

A `jniLibs/` mappában lévő előre fordított Pojav binárisok és a Rust híd
(`libandroid_bridge.so`) a repóban vannak, így `-SkipRust`-tal is buildelhető.

### Tesztek

```powershell
cargo test -p launcher-core     # 40 teszt
cargo test -p android-bridge    # 2 teszt (hálózat nélküli folyamat)
```

A `launcher-core` példái hoston valós adatokkal futtathatók:

```powershell
cargo run -p launcher-core --example net_probe
cargo run -p launcher-core --example jre_probe
```

### jvm-probe

Önálló CLI, amely `dlopen`-nal betölti a `libjvm`-et, meghívja a
`JNI_CreateJavaVM`-ot, kiírja a rendszer-property-ket, majd opcionálisan
futtat egy főosztályt:

```powershell
cargo run -p jvm-probe -- <libjvm> <java_home> [--classpath <cp>] [--opt <opció>]... [főosztály [argumentumok...]]
```

Példa hoston:

```powershell
jvm-probe C:\...\jdk-17\bin\server\jvm.dll C:\...\jdk-17
```

Androidra a bináris `cargo ndk`-val fordul; a kicsomagolt JRE-vel a telefonon
vagy emulátoron kipróbálható (pl. `adb push` a `/data/local/tmp/` alá, vagy
`run-as me.gabix.mvplauncher` a privát `files/runtime/jre17` könyvtárból). A `jvm-probe`
bizonyítja, hogy a JRE 17 valóban elindítható a cél-eszközön — ez az M2
előfeltétele. Az app saját folyamatában szándékosan nem hív JVM-et: egy JVM
folyamatonként egyszer hozható létre, és a játék kilépésekor az egész folyamat
kilép (ezt majd külön folyamat/Activity kezeli az M2-ben).

## Fájlok az eszközön

A launcher gyökere az app privát `filesDir`-ja (`files/`), a desktop
elrendezést követi:

```
files/
├─ settings.json
├─ versions/<verzió>/          # verzió JSON, kliens jar, Fabric profil
├─ libraries/                  # Mojang + Fabric + LWJGL könyvtárak
├─ assets/                     # asset index + objektumok
├─ runtime/jre17/              # kicsomagolt JRE 17 (.mvp-installed marker)
└─ instances/<verzió>/
   ├─ mods/  mods-disabled/    # aktív / kikapcsolt modok
   └─ config/ logs/ saves/ resourcepacks/ shaderpacks/ crash-reports/ screenshots/ debug/
```

## M2 — a Minecraft tényleges futtatása

Az M2 célja, hogy a „Játék indítása” valóban elindítsa a Fabric loadert és a
Minecraftot a telefonon. Ehhez a PojavLauncher által használt, bevált
komponensek kellenek (saját folyamatban, a `jvm-probe`-bal bizonyított
`JNI_CreateJavaVM` úton):

- **LWJGL 3 / GLFW helyettesítő** (EGL + OpenGL ES 3, Android natív ablak),
- **OpenAL** `libopenal.so` (Androidra fordítva) a hanghoz,
- **JNI-események** (érintés, billentyűzet, kontroller) és Android input
  hidak a játék felé,
- **külön folyamat** a JVM számára (a JVM nem indítható többször ugyanabban
  a folyamatban).

A kapcsolódó PojavLauncher komponensek licence tipikusan **LGPL-3.0** (a
PojavLauncher projekt és az LWJGL/GLFW/OpenAL származékok saját licenceik
szerint); a saját kódunk MIT licencű. A komponensek beépítésekor a
licenc- és forráselérhetőségi kötelezettségeket be kell tartani.

### M2 1. lépés — JVM + Fabric loader (kész)

- **`GameActivity`** (`android:process=":game"`): a JVM folyamatonként egyszer
  hozható létre, ezért a játék külön folyamatban fut. A képernyő a státuszt
  (`game-status.json`) és a naplót (`game-stdout.log`) pollozza 500 ms-onként,
  a sorokat a logcatbe (`mvp-game`) is továbbítja; „Folyamat leállítása” gomb.
- **`nativeLaunchGame(version)`** → `launch_game_async`:
  - `prepare_launch` még szinkron építi fel a `LaunchPlan`-t, és az
    előkészítés minden hibáját (`ok: false`) azonnal visszaadja;
  - sikeres előkészítés után egy **külön natív szál** (`mvp-jvm`,
    `std::thread`) hozza létre a JVM-et (`JNI_CreateJavaVM`) és futtatja a
    főosztályt (`net.fabricmc.loader.impl.launch.knot.KnotClient` `main`),
    a hívás pedig azonnal `{"ok":true,"async":true,…}`-vel tér vissza.
  - Miért nem a Java `bg.execute` szálon? A Pojav natív hídja
    (`org.lwjgl.glfw.CallbackBridge` `nativeSetGrabbing`, vágólap) a JVM
    száláról `AttachCurrentThread` + `DetachCurrentThread`-et hív a Dalvik
    VM-en. Ha a JVM ugyanazon a Dalvik-szálon futna (Java frame alatt), az
    ART `attempting to detach while still running code` hibával abortálna
    (SIGABRT). A külön natív szálon ez nem történik meg.
  - A játék végét a `GameActivity` a status-fájlból követi (`running` →
    `exited` / `failed`); a `nativeLaunchGame` sikeres async visszatérése
    után az overlay nem jelenik meg azonnal, csak hiba vagy kilépés esetén.
- **JRE natív könyvtárak:** a `libjvm.so` a `lib/server/`-ben van, és a többi
  JRE `.so` (libjava, libnet, libnio, libzip…) ezt és egymást igénylik. Mivel
  abszolút útvonalú `dlopen`-nal betöltött könyvtárak `DT_NEEDED` függőségeit
  az Android linker csak a névtérben már betöltött könyvtárak között keresi,
  a híd a JVM létrehozása előtt előtölti a JRE `.so` fájljait (előbb
  `libjvm.so`, majd a többi függőségi sorrendben, `RTLD_NOW | RTLD_GLOBAL`).
- **Kimenet:** a Java stdout/stderr a `instances/<ver>/logs/game-stdout.log`-ba
  (`dup2`), a log4j a `logs/latest.log`-ba ír; a folyamat munkakönyvtára az
  instance könyvtár (`set_current_dir`), a temp a `instances/<ver>/tmp`.
- **Állapot:** `instances/<ver>/logs/game-status.json`
  (`state`: `starting` / `running` / `failed` / `exited`, `message`,
  `updatedAt`).
### M2 2. lépés — renderelés (kész)

- **Pojav binárisok a `jniLibs/<abi>/`-ban** (mindhárom ABI-ra):
  `libpojavexec.so`, `libgl4es_114.so`, `liblwjgl.so`, `liblwjgl_opengl.so`,
  `liblwjgl_stb.so`, `liblwjgl_tinyfd.so`, `libopenal.so`, `libfreetype.so`.
  Az `assets/lwjgl3/lwjgl-glfw-classes.jar` a Pojav-féle LWJGL 3.3.3 +
  GLFW stub osztályokat tartalmazza; a `GameActivity` másolja a
  `files/runtime/lwjgl3/` alá. Az APK-ban
  `android:extractNativeLibs="true"` + `packaging.jniLibs.useLegacyPackaging`
  kell, hogy a `.so`-k valódi fájlként legyenek elérhetők a natív könyvtárból
  (a GL4ES/LWJGL abszolút útvonalról `dlopen`-ol).
- **Java hidak:** `net.kdt.pojavlaunch.utils.JREUtils` (a `libpojavexec.so`-t
  betölti, `setupBridgeWindow(Surface)` / `releaseBridgeWindow()`), és a
  Dalvik oldali `org.lwjgl.glfw.CallbackBridge` (a `RegisterNatives` célja:
  `nativeSendKey`, `nativeSendChar`, `nativeSendMouseButton`,
  `nativeSendCursorPos`, `nativeSendScroll`, …; vágólap, grab állapot).
  A JVM oldalon ugyanilyen nevű `CallbackBridge` van a jar-ban.
- **`GameActivity`:** `SurfaceView` + overlay (státusz, napló, „Folyamat
  leállítása”); a felület létrejöttekor `JREUtils.setupBridgeWindow`, majd
  háttérszálon jar-másolás → `NativeBridge.init` (runtime infóval) →
  `NativeBridge.launchGame` (aszinkron, lásd 1. lépés). Futó játék közben az
  overlay eltűnik, hiba / kilépés esetén újra megjelenik. Fullscreen
  immersive + keep-screen-on. A játék **fekvő** (`sensorLandscape`), a
  launcher álló marad.
- **Runtime infó (Kotlin → Rust):** `nativeLibDir`, `osVersion`, `timezone`,
  `language`, `width`, `height`, `glEsVersion`. A Rust `AndroidRuntime`
  (`build_plan_android`) ebből készíti a Pojav JVM-opciókat:
  `-Dorg.lwjgl.opengl.libname=libgl4es_114.so`,
  `-Dorg.lwjgl.freetype.libname=<native>/libfreetype.so`,
  `-Dorg.lwjgl.librarypath`, `-Djava.library.path=<natives>:<native>`,
  `glfwstub.windowWidth/Height`, `glfwstub.initEgl=false`,
  `fml.earlyprogresswindow=false`, `loader.disable_forked_guis=true`,
  `jdk.lang.Process.launchMechanism=FORK`, `jna.boot.library.path`,
  `os.name=Linux`, `os.version=Android-<rel>`, `-XX:ActiveProcessorCount`,
  `ext.net.resolvPath` (a `files/resolv.conf`-ra), `-Dmvp.glEsVersion`.
- **Környezet (`game::setup_pojav_runtime`, a JVM előtt):**
  `POJAV_RENDERER` / `LIBGL_ES` a készülék GLES-verziója szerint
  (`opengles3` + `LIBGL_ES=3`, vagy GLES2-only készüléken `opengles2` +
  `LIBGL_ES=2`), `FORCE_VSYNC=false` (a natív kód `strcmp`-el olvassa, nem
  lehet NULL), `LIBGL_MIPMAP=3`, `LIBGL_NOERROR=1`, `LIBGL_NOINTOVLHACK=1`,
  `LIBGL_NORMALIZE=1`, `POJAV_EMUI_ITERATOR_MITIGATE=1`,
  `POJAV_NATIVEDIR`, `JAVA_HOME`, `HOME`, `TMPDIR`, `LD_LIBRARY_PATH`; a
  `libgl4es_114.so` és `libopenal.so` előtöltése.
- **Ellenőrizve (emulátor, x86_64, Android 11 / API 30, SwiftShader GLES 3):**
  EGL 3.0 kontextus létrejön (`gl_bridge.c`), a GL4ES internals a
  `SurfaceView` felületére kötődik, a Fabric betölt, a `RenderSystem`
  inicializál, OpenAL `OpenSL` eszközön indul („Sound engine started”), a
  textúrák betöltődnek, és a Minecraft 1.19.4 címe / első indítási képernyője
  kirajzolódik. (GLES2-only emulátoron a GL4ES GLSL 150 `texture()` hívása
  nem fordul le, ezért ott `-feature GLESDynamicVersion` kell az
  emulátorhoz; a valódi, GLES3-as telefonokon ez nem kérdés.)

### M2 3. lépés — fekvő nézet és input (kész)

- **Fekvő játékablak:** a `GameActivity` a manifestben
  `android:screenOrientation="sensorLandscape"`, így a játék képernyője
  fekvő, a launcher pedig álló marad. A natív oldal a
  `NativeBridge.runtimeInfo`-ból kapott **tényleges ablakméretet** adja
  `--width`/`--height`-ként (és `glfwstub.windowWidth/Height`-ként), így a
  Minecraft `Window` és a `SurfaceView` mérete egyezik; ez teszi pontossá a
  kurzort és a koppintásokat (a desktop default 854×480 csak akkor érvényes,
  ha nincs Android runtime infó).
- **Ablakméret szinkron:** a `GameActivity` a `SurfaceView` méretét a
  `CallbackBridge.sendUpdateWindowSize`-szal is közli (a `surfaceChanged`
  után és az input híd felállításakor), ezért a hover/koppintás koordinátái
  a valós ablakba esnek.
- **Képernyős vezérlő (`TouchControlsView`):** a játékablak fölött áttetsző,
  szögletes, keret nélküli gombok 30% fekete háttérrel (`#4D000000`) és fehér
  sima (Roboto Regular, 14u) felirattal/glyphhel – pontosan a PojavLauncher
  `default.json` / `ControlButton` stílusa. **Minden gomb mindig látható**
  (grab és menü/nem-grab módban is): bal felül a DEBUG, CHAT, KEYBOARD, TAB
  sor, alatta a 3RD; fent középen a fogaskerék (⚙, a PojavLauncher
  `DrawerPullButton`-ja, ~40% fehér ikon): a jobb oldali menüpanelt
  nyitja/zárja (a PojavLauncher World/More fül nem a launcher UI-ja, ezért
  nincs); jobb felül a MOUSE; bal lent a 3×3-as D-pad (PRI, ▲, SEC / ◀, ◇, ▶
  / GUI, ▼, INV); jobb lent a JUMP. A gombok virtuális egér nélkül is
  működnek (pl. a pause menüből vagy inventoryból a GUI/INV gombbal).

  Overlay nyitva vagy PC módban minden gomb rejtve van. A teljes képernyős
  réteg fogja az összes érintést: a gombra eső ujjakat a vezérlő kapja
  (nyomvatartás = `PRESS`, felengedés = `RELEASE`), a többi ujj a szabad
  területen nézés/kurzor marad. Minden gomb állapota ujjhoz kötött, ezért
  egyszerre több gomb is nyomva tartható (pl. ▲ + nézés), és a gombról
  lecsúszó ujj felengedi a gombot. A lenyomott gomb világosabb fehér réteget
  kap (`#3CFFFFFF`); a KEYBOARD kapcsoló bekapcsolva teal zöld
  (`#802E9E8F`, a felirat fehér marad), kikapcsolva 30% fekete. A MOUSE gomb
  színe nem változik: be- és kikapcsolva is 30% fekete – bekapcsolva csak a
  virtuális egér (kurzor) jelenik meg, kikapcsolva eltűnik.
  - **Bal felső menüsor (mindig látható):** DEBUG (F3, 292 – debug info
    ki/be), CHAT (T, 84 – chat nyitása), KEYBOARD (a képernyő-billentyűzet
    ki-/bekapcsolása, lásd lent), TAB (258 – játékoslista/tab), alatta 3RD
    (F5, 294 – kamera nézet).
  - **Fent közép (mindig látható):** fogaskerék (⚙) gomb a PojavLauncher
    `DrawerPullButton`-jának megfelelő ikonnal (tömör fogas kerék, lyukkal,
    ~40% fehér): koppintva a jobb oldali menüpanel (198u széles, `#424242`,
    sorok: „Log output”, „Send custom keycode”, „Quick settings”, „Custom
    controls”; 14u fehér Roboto Regular szöveg, 49u első sor, majd 47u sor +
    2u `#4F4F4F` elválasztó) nyílik/záródik; a bal oldali átlátszó részre
    koppintva is záródik. A HUD a panel mellett látható marad.
    A **„Quick settings”** a PojavLauncher paneljének másolata (jobb oldalon,
    280u széles, `#181818` lekerekített panel, 12u felső/alsó margó, jobb
    margó 16u-1px; 22u fehér „Quick settings” cím, 1u `#343434` elválasztó,
    görgethető tartalom, alul 48u sávban CANCEL (balra) / OK (jobbra), 14u
    fehér szöveg; címkék 14u `#BABABA`, értékek jobbra igazítva 75u sávban;
    csúszka sáv 2u, thumb 6u sugár, `#80CBC4` / `#494949`; kapcsoló
    32u×20u, OFF `#5E5E5E`/`#B9B9B9`, ON `#384E4C`/`#80CBC4`). Sorok és
    tartományok (Pojav-értékek):
    - Resolution Scaler 25–100% (5% lépés, alap 100%): élőben
      `SurfaceHolder.setFixedSize()` a natív felületméret arányában (a kép
      alacsonyabb felbontáson renderel, a SurfaceView kitölti);
    - Enable gyroscope controls (kapcsoló): csak akkor látszik, ha az eszköz
      ad giroszkóp szenzort (game/rotation vector vagy `TYPE_GYROSCOPE`);
      bekapcsolva megjelenik az Invert X axis, Invert Y axis és a
      Gyroscope controls sensitivity 25–300% (5% lépés, alap 100%) – a
      `GyroControl` átirata (game rotation vector, küszöbök, warmup,
      OrientationEventListener, grab módban kurzormozgatás, nem-grab + VM
      módban a virtuális kurzor);
    - Mouse Speed 25–300% (5% lépés, alap 100%): a virtuális egér
      sebességét skálázza;
    - Disable gestures (kapcsoló): bekapcsolva grab módban kikapcsolja a
      rövid koppintás = bal klikk, a hosszú nyomás = bal gomb és a kétujjas
      jobb klikk gesztusokat (a HUD-hotbar koppintás és a háromujjas overlay
      marad), és elrejti a Trigger long press delay csúszkát;
    - Trigger long press delay 100–1000 ms (10 ms lépés, alap 300 ms): a
      hosszú nyomás (grab és virtuális egér) és a koppintás küszöbe.
    A csúszkák/kapcsolók változása **azonnal** érvényesül; az **OK** menti
    (prefs: `quick_resolution`, `quick_mouse_speed`, `quick_gyro`,
    `quick_gyro_invert_x`, `quick_gyro_invert_y`, `quick_gyro_sensitivity`,
    `quick_disable_gestures`, `quick_long_press`), a **CANCEL**, a Back és a
    panelen kívülre koppintás visszaállítja a megnyitáskori értékeket; a
    megnyitáskor a tartalom a tetejére ugrik.
    A „Send custom keycode” ugyanaz, mint a PojavLauncherben: sötét dialógus
    a címmel és görgethető listával az Android `KeyEvent`-nevekkel (`KEYCODE_`
    nélkül: UNKNOWN, HOME, BACK, 0–9, DPAD_*, A–Z, LEFT_BRACKET, RIGHT_BRACKET,
    BACKSLASH, SEMICOLON, APOSTROPHE, SLASH, AT, PLUS, PAGE_UP, PAGE_DOWN,
    ESCAPE, CTRL_LEFT, CTRL_RIGHT, CAPS_LOCK, BREAK, MOVE_HOME, MOVE_END,
    INSERT, F1–F12, NUM_LOCK, NUMPAD_*, 106 elem, pontosan a Pojav
    `EfficientAndroidLWJGLKeycode` sorrendjében és GLFW-kódjaival; az
    `EfficientAndroidLWJGLKeycode.generateKeyName()` + `execKeyIndex()`
    mintájára); egy sorra koppintva a hozzá tartozó GLFW kód rövid leütése
    (`PRESS`, majd 120 ms múlva `RELEASE`) megy a játékba.
    A **„Custom controls”** a PojavLauncher `CustomControlsActivity` +
    `ControlLayout` szerkesztőjének másolata: a HUD helyett a
    `ControlEditorView` jelenik meg (`#181818` háttér, felül a tiplista,
    fent középen a fogaskerék, a controlmap elemei lapos, keret nélküli
    gombokként). Az adatmodell és a JSON ugyanaz, mint a Pojav
    `ControlData` / `ControlDrawerData` / `ControlJoystickData`
    (v8, `scaledAt: 100`, Pojav mezőnevek). A főbb viselkedések:
    - **Kijelölés:** a panel a kijelölt elem ellentétes oldalán jelenik meg
      (`EditSidePanel`: Name, Size, Mapping 4 kulcsa a „Send custom keycode”
      listával, Toggleable, Mouse pass-thru, Swipeable, Background/Stroke
      color → színválasztó, Stroke width, Corner radius, Button Opacity,
      Visibility In-game/In-menu; drawernél Orientation váltó; joysticknál
      Forward lock és Absolute). A Pojav `ControlHandleView` 22u-s teal
      fogantyúja a gomb jobb alsó sarkában van (`x = rect.right`,
      `y = rect.bottom`, `translationZ 10.5`). Az `ActionRow` (40u magas,
      3 egyenlő súlyú gomb: DELETE / CLONE / ADD SUB-BUTTON) a gomb fölött
      jelenik meg, ha van hely fölötte, különben alatta, vízszintesen
      középre igazítva (`translationZ 11`, `elevation 5`); az Add sub-button
      csak drawer kijelölésekor látszik.
    - **Húzás:** 8 px küszöb után mozgat; a Pojav `snapAndAlign` szerint
      6u távolságon belül a szomszédokhoz pattint (alá/fölé/mellé, 2u
      margóval), és a pozíciót dinamikus kifejezéssé alakítja
      (`DynamicPos.generateX/Y`, pl. `0.13375 * ${screen_width}`,
      `... - ${height} - ${margin}`,
      `px(50.0) /100.0 * ${preferred_scale}`), így más képernyőméreten is
      a helyén marad.
    - **Átméretezés:** a fogantyú húzása a Pojav `ControlHandleView`
      `setWidth/setHeight` + `regenerateDynamicCoordinates` mintájára élőben
      átméretez (1u alsó korláttal) és újraszámolja a pozíciót.
    - **Színválasztó:** a Pojav `ColorSelector` másolata (SV négyzet,
      előnézet, sakktábla, hex mező, alpha- és hue-csík). A hex azonnal
      érvényesül, ha 6/8 jegyű érvényes hex; érvénytelen beírásnál a szöveg
      piros, a következő érvényes színnél visszaáll fehérre (szándékos
      eltérés a Pojavtól, ahol csak elvesztett fókuszra érvényesül).
    - **Menü (a fent középen lévő fogaskerékre):** a Pojav 7 sora: Add
      button, Add button drawer, Add joystick, Load, Save, Select default
      controlmap, Export controlmap. Az új elemek a Pojav `ControlData()`
      alapértékeivel jönnek létre (50×50u, 800.0 / 360.0 abszolút px, név
      „button” / „Drawer”), a Clone a `0.5 * ${screen_width}` /
      `0.5 * ${screen_height}` fejezettel a középre teszi a klónt; a Load,
      a Select default controlmap és az Export (megosztó a JSON szöveggel)
      a Pojav `openLoadDialog` / `openSetDefaultDialog` / export mintájára
      működik.
    - **Mentés / kilépés:** a Save „Save” dialógus (EditText a fájlnévvel,
      CANCEL / OK, üres névnél „This field can't be empty”). Módosítás után
      a Back „Save” dialógust ad „SAVE AND EXIT” gombbal (a
      `openSaveDialog(editorExitable)` mintájára), módosítás nélkül
      „Leaving?” / „Are you sure you want to exit?” (NO / YES). A mentés a
      `files/controlmaps/<név>.json` fájlba ír, kilépés után a HUD a
      lemezről tölti újra az aktív mapet (`ControlMaps.loadActive`). A
      szerkesztő tetején, a fogaskerék alatti **Exit** gomb ugyanezt a
      kilépést indítja (a Back helyett koppintással).
    - **Módosítás-jelölés:** hozzáadás, törlés, klónozás, húzás,
      átméretezés, panel- és színváltozás jelöl; a Load / Select default /
      Export / mentés törli.
    - **Tesztelve (emulátor, 1600×720):** DEBUG / 3RD / TAB kijelölés (a
      fogantyú mindig a gomb jobb alsó sarkán), színválasztó (hex, hue, SV,
      alpha, élő frissítés, érvénytelen hex után fehér szöveg), húzás + snap
      (a mentett kifejezés kiértékelve ugyanoda adja a TAB-ot a ◇ mellé),
      fogantyús átméretezés (50×50u → 69,83×69,83u, a JSON-ban a w/h
      frissült), Clone (a klón a középre kerül, a `0.5 * ${screen_width}`
      kifejezéssel), Delete, Add button / Add button drawer / Add joystick,
      Add sub-button (nem-FREE drawer sub-gombjánál nincs fogantyú, ahogy a
      Pojav `ControlSubButton`-nál), Load, Select default controlmap,
      Export (share sheet a JSON szöveggel), Save, Back módosítás nélkül
      („Leaving?”) és módosítás után („SAVE AND EXIT” → HUD újratöltés, a
      toast kiírja a fájl útját).
  - **Jobb felső sarok (mindig látható):** MOUSE (emulált egér ki/be; a gomb
    színe nem változik, mindig 30% fekete – bekapcsolva csak a virtuális egér
    jelenik meg).
  - **Bal alsó 3×3-as D-pad:** PRI (bal egérgomb nyomva tartva – ütés/törés),
    ▲ (W 87 – előre), SEC (jobb egérgomb nyomva tartva – lerakás/használat),
    ◀ (A 65 – balra), ◇ SNEAK (Left Shift 340 – lopakodás), ▶ (D 68 – jobbra),
    GUI (ESC 256 – pause menü/menü bezárása), ▼ (S 83 – hátra), INV (E 69 –
    inventory).
  - **Jobb alsó sarok:** JUMP (Space 32 – ugrás) a PojavLauncher `⬛` glyphjelével (szürke nagy négyzet ikon).
  - **Nincsenek külön hotbar slotgombok:** a slotváltás a Minecraft
    HUD-hotbarjára koppintva (vagy hardver 1–9 billentyűvel) történik.
  - **HUD-hotbar koppintás (grab módban):** a képernyő alján látható Minecraft
    hotbar slotjára rövid koppintva (< 300 ms, nem mozdult ujj) a megfelelő
    slot választódik ki (GLFW 49..57), és nem megy bal klikk. A hotbarról
    induló **húzás** továbbra is nézés (PC módban bal gombos bányászat), a
    slot nem vált. Menüben/inventoryban (nem-grab) a hotbar helyére koppintva
    nem történik slotváltás (ott nincs HUD-hotbar).
    A találati téglalap a Minecraft geometriájából számolódik: a hotbar
    182×22 GUI px, vízszintesen középen, a képernyő aljához igazítva; a
    GUI-skála az `options.txt` `guiScale` értéke (0 = auto: a legnagyobb `s`,
    amivel `winW/(s+1) >= 320` és `winH/(s+1) >= 240`; 1600×720-on `s=3`,
    sáv x = 527..1073, y = 654..720, slotonként 60 px). A slot indexe
    `((winX - left) / (20*s)).toInt().coerceIn(0, 8)`; a koppintás felül a
    kijelölő keret miatt 2 GUI px ráhagyással.
  - **Elrendezés:** a gombok a 800×360-as tervezési egységhez skálázódnak
    (`u = min(w/800, h/360)`), a sarkokhoz horgonyozva; a bal felső sor
    gombjai 80×30u-sak (3u margó, 2u hézag, y = 3..33u; a 3RD y = 35..65u),
    a MOUSE 80×30u a jobb szélen, a fogaskerék 40×20u fent középen, a D-pad
    cellái 50×50u-sak 2u hézaggal (bal 3u, alsó 1u), a JUMP 50×50u a jobb
    alsó saroktól 53u/50u behúzással; más képarányú telefonon is elférnek.
- **Képernyő-billentyűzet (KEYBOARD gomb):** a gomb megnyomására a rendszer
  IME-je (a telefon billentyűzete) jelenik meg, a játék **végig teljes
  méretben** fut (`SOFT_INPUT_ADJUST_NOTHING`, a Minecraft GUI-skála és a
  képernyő nem zsugorodik), a billentyűzet ráúszik a játékra.
  - A bevitelt egy rejtett, 1×1 px-es, átlátszatlan `EditText` (`keyInput`,
    `TYPE_CLASS_TEXT` javaslatok nélkül, `IME_ACTION_SEND` küldés gombbal)
    fogadja; a szöveg **különbségét** (közös előtag/utótag) a TextWatcher
    számolja: a törölt részek backspace-t (`GLFW 259`), a beírt karakterek
    `sendChar`-t, a `\n`/`\t` Entert/Tabot adnak a játéknak. Így a
    billentyűzet javító/composing frissítései is helyesen mennek át. Üres
    mezőnél a backspace (IME `deleteSurroundingText`, hardver DEL) közvetlenül
    a játékba megy (pl. a Minecraft chatjében már beírt szöveg törléséhez).
  - **Előnézeti sáv (`keyPreview`):** a képernyő tetején, nagy félkövér
    betűkkel, sötét lekerekített háttéren mutatja a beírt szöveget (üresen
    „Írd be a szöveget…”), hogy a Minecraft saját chat-sora (amit a
    billentyűzet takarhat) helyett is olvasható legyen. A billentyűzet
    zárásakor eltűnik.
  - **Enter / küldés gomb:** Entert küld a játékba (chat elküldése, mező
    jóváhagyása), majd üríti a rejtett mezőt.
  - **Zárás:** a KEYBOARD gomb újra, a rendszer Back gombja (előbb
    `onKeyPreIme`, majd `handleBack`), a billentyűzet saját küldés/tovább
    gombja (ekkor az IME zárul, az aktuális kapcsolat `closeConnection`-je
    állítja vissza az állapotot), illetve overlay nyitása vagy PC módba
    váltás. Nyitott billentyűzet mellett a játékra koppintás/húzás nem veszi
    el a fókuszt (a vezérlő ilyenkor nem fókuszálható érintésre).
  - **Állapot-szinkron:** a `closeConnection` csak akkor számít zárásnak, ha
    az **aktuális** IME-kapcsolaté (gyors ki-/bekapcsolásnál a régi kapcsolat
    késve érkező bontása különben tévesen zártnak jelentené a nyitott
    billentyűzetet). API 30+ a `pollOnce` a WindowInsets IME-láthatóságából
    is ellenőriz (1,5 s türelemidő után), így a billentyűzet saját elrejtő
    gombja is visszaállítja az állapotot.
- **PC mód (képernyős gombok kikapcsolása):** az overlay „Képernyős gombok”
  gombja ki-/bekapcsolja a vezérlőt (`mvp_prefs` → `touch_controls`, alapból
  be). Kikapcsolva a gombok rejtve vannak és nem fogják el az érintéseket,
  grab módban pedig a szabad területre lenyomás azonnali **bal egérgomb**
  (ütés, blokk törése nyomvatartással), a húzás közben a nézés megy, a
  felengedés felengedi a gombot. Ilyenkor az overlay a **F10** vagy **Menu**
  billentyűvel nyitható (a képernyős MENU gomb rejtve van). Visszakapcsolva a
  régi koppintásos viselkedés él (koppintás = bal klikk, húzás = nézés).
- **Érintés (`handleTouch`):**
  - **Emulált egér bekapcsolva:** az érintés a `handleVirtualMouseTouch`-be
    megy (lásd fent: touchpad, koppintás/hosszú nyomás/két ujj/harmadik ujj),
    a képernyős gombok pedig grab és nem-grab módban is élnek.
  - **Nem-grab módban (menük, inventory, chat), emulált egér nélkül:** az ujj
    az egérmutató, a lenyomás bal klikk; a húzás a kurzort mozgatja. A
    mindig látható gombokra (DEBUG/CHAT/KEYBOARD/TAB/3RD/MENU, MOUSE) eső
    ujjat továbbra is a vezérlő kapja.
  - **Grab módban (világban), gombok bekapcsolva:** a szabad területen húzás =
    relatív nézés (`lookBy`), rövid koppintás = bal klikk, két szabad ujj
    koppintása = jobb klikk, három szabad ujj = overlay ki/be. A HUD-hotbar
    slotjára koppintva slotváltás (lásd fent); a hotbarról induló húzás nézés.
  - **Grab módban, PC módban:** a hotbaron kívüli lenyomás = bal egérgomb
    nyomva (bányászat), húzás = nézés, felengedés = bal egérgomb fel; a
    hotbarról induló húzásnál a bal gomb csak a slop túllépésekor nyomódik le
    (és a húzás nézés/bányászat), a hotbarra koppintás pedig slotváltás. Két
    szabad ujj koppintása = jobb klikk, három szabad ujj = overlay.
  - A grab állapotot a `CallbackBridge.isGrabbing` adja (a Pojav natív kódja
    állítja `onGrabStateChanged`-del); a `GameActivity` `syncGrabState`
    követi: grab-váltáskor a nyomva tartott gombok és a szabad ujjak
    felengednek, a képernyős vezérlő ki-/bekapcsol.
- **Emulált egér (MOUSE gomb):** a jobb felső sarok MOUSE gombja
  be-/kikapcsolja a virtuális egeret (`setVirtualMouse`; nem perzisztens,
  alapból ki; a mindig látható gombok miatt menüből is elérhető). A gomb
  színe nem változik (mindig 30% fekete); bekapcsolva a virtuális egér
  (kurzor) megjelenik, kikapcsolva eltűnik. A D-pad és a JUMP be- és
  kikapcsolva is mindig látszik. Bekapcsolva a szabad terület
  **touchpadként** működik. A játékba a `CallbackBridge`-en át ugyanazok az
  események mennek, mint egy valódi egérnél (`sendCursorPos`, `sendMouseButton`).
  - **Nem-grab módban (menük, inventory, chat, pause):** a képernyőn saját
    kurzornyíl jelenik meg (a játék kurzora helyett, csak itt látható); a
    szabad területen húzás a kurzort mozgatja (relatív, `VM_SENSITIVITY=1.6`,
    a hover a Minecraft `mouseMoved`-jén megy át), a hosszú nyomás és a klikk
    előtt a kurzorpozíció is elküldésre kerül.
    - **koppintás** (< 300 ms, nem mozdult) = bal klikk (`mouseClicked`);
    - **hosszú nyomás** (300 ms) = bal gomb nyomva tartása (pl. tárgy
      áthúzása, csúszka, „Back to Game”);
    - **kétujjas koppintás** = jobb klikk;
    - **harmadik ujj** = launcher overlay ki/be.
  - **Grab módban (világban):** ugyanazok a gesztusok, de húzás = relatív
    nézés (`lookBy`, a `CallbackBridge.mouseX/Y` tükör eltolásával), rövid
    koppintás = bal klikk (ütés), hosszú nyomás = bal gomb tartva (bányászat),
    kétujjas koppintás = jobb klikk (lerakás/használat), harmadik ujj =
    overlay. A HUD-hotbar slotjára koppintva slotváltás (nem bal klikk, és a
    hosszú nyomás sem indul be rajta); a hotbarról induló húzás nézés.
  - **Grab-váltás:** a `syncGrabState` a kurzort a képernyő közepére teszi, a
    touchpad-gesztust megszakítja (`cancelVmTouch`), és nem-grab felé váltva
    elküldi a középre állított pozíciót; a kurzornyíl csak nem-grab módban,
    futó játékban és overlay nélkül látszik.
  - **Kikapcsolás:** PC módba váltva (`Képernyős gombok: KI`) az emulált egér
    automatikusan kikapcsol; MOUSE gombbal újra bekapcsolható.
- **Valódi egér (USB/Bluetooth vagy `SOURCE_MOUSE`-t adó emulátor):**
  - menükben a hover mozgatja az egérmutatót, a görgő `sendScroll`-t küld;
  - grab módban a `TouchControlsView` pointer capture-t kér, így a relatív
    mozgás (`AXIS_RELATIVE_X/Y`) nyomvatartás nélkül fordítja a kamerát, a
    gombok (bal/jobb/középső) és a görgő is átmegy;
  - ha az eszköz nem ad egér-eseményt (pl. az API 30-as AVD, ahol a host
    egeret érintésként, multi-touchként kapja az Android), akkor a fenti
    érintéses/PC módos út érvényes: az emulátoron az egér **ujjként**
    viselkedik (húzással nézel, kattintással ütsz).
- **Back = ESC (`handleBack` / `dispatchKeyEvent`):** a Back gomb Escape-et
  küld a játéknak (pause menü), grab módban ez ki is kapcsolja a grab-ot.
- **Hardver billentyűzet:** a `dispatchKeyEvent` a fontosabb billentyűket
  (betűk, számok, F1–F12, Shift/Ctrl/Alt, nyilak, szóköz, Enter, Tab, Backspace,
  stb.) GLFW kulcskódra fordítja és `CallbackBridge.sendKey`-jel továbbítja;
  szövegbevitel (chat) `sendChar`-ral megy. Teszt: `input keyevent 48` (T)
  megnyitja a chatet, `input text hello` beírja a szöveget, Back (ESC) zárja.
  A **Menu** billentyű (Android 348) nem megy a hídba, mert a Pojav
  `keyDownBuffer`-e 317 bájtos és a 348-31=317 túlindexelne – helyette az
  overlay-t váltja, akárcsak az F10. Valódi billentyű-eseménnyel (az AVD
  `AT Translated Set 2 keyboard` eszközére `sendevent`-tel) igazolva: W
  nyomvatartása mozgat, E inventoryt nyit, ESC pause menüt, T chatet nyit,
  a chatbe írt betűk helyesen jelennek meg.
- **Ellenőrizve (emulátor, fekvő 1600×720):** címképernyő → Singleplayer →
  világ kiválasztása → „Play Selected World” → világ betölt
  (`grab state -> true`) crash nélkül; húzás jobbra fordítja a nézetet;
  koppintás bal klikk; Back = pause menü (`grab state -> false`), „Back to
  Game” visszalép (`grab state -> true`); T + szöveg = chat, Back zárja.
  A képernyős vezérlővel igazolva (a HUD korábbi gombneveivel: BREAK=PRI,
  PLACE=SEC, W/A/S/D=▲/◀/▼/▶, SNEAK=◇, ESC=GUI, F3=DEBUG, KEYS=KEYBOARD,
  a slotgombok helyett hotbar-koppintás): slot 3 kiválasztása, W/D nyomva
  tartása (mozgás), BREAK tartva (dirt blokk eltört és dropként megjelent),
  slot 1 + PLACE (dirt lerakva, a slot kiürült), INV (inventory nyílt, Back zárta, a
  gombok visszatértek), CHAT (chat nyílt, `input text hello` beírta, Back
  zárta), F3 (debug info ki/be), ESC (pause menü), MENU (overlay, „Vissza a
  játékhoz” után a gombok visszatértek), szabad területen húzás (nézés),
  rendszer Back (ESC). PC mód (overlay → „Képernyős gombok: KI (PC mód)”): a
  gombok eltűntek, a szabad területen húzás fordította a nézetet, a
  nyomvatartott bal klikk eltört egy fűblokkot (dirt drop, slotban 2 dirt),
  F10 (`input keyevent 140`) megnyitotta az overlayt, visszakapcsolva a
  gombok és az INV újra működtek. Hardver billentyű-úton (`sendevent` az
  `AT Translated Set 2 keyboard` eszközre) igazolva: W nyomvatartás =
  mozgás, E = inventory, ESC = pause menü, T = chat, betűk beírása = „hello”.
  **Emulált egérrel igazolva (emulátor, multi-touch `sendevent`-tel a
  `/dev/input/event2` eszközre):** MOUSE gomb → a virtuális egér bekapcsol (a
  gomb fekete marad); inventoryban a
  kurzornyíl a képernyő közepén, a szabad területen húzás mozgatja, a
  receptkönyv gombra érve megjelenik a hover kiemelés, virtuális koppintásra
  kinyílik a receptkönyv; az ESC gomb nem-grab módban bezárja az inventoryt
  (a képernyős gombok menüben is látszanak és működnek); grab módban húzás =
  nézés, hosszú nyomás (1800 ms) = dirt blokk kitört és a hotbar 0. slotjába
  került; pause menüben a „Back to Game” kiemelése hoverrel, virtuális
  koppintással visszalépés grab módba; kétujjas koppintás = jobb klikk
  (kiválasztott dirt lekerült: 6 → 5, lerakott blokk a világban); háromujjas
  koppintás grab és nem-grab (inventory) módban is kinyitja a launcher
  overlayt, „Vissza a játékhoz” után az inventory a kurzorral visszatér; a
  MOUSE gomb ki/be grab módban (a gomb színe nem változik, mindig 30%
  fekete); PC mód („Képernyős gombok: KI (PC mód)”) után a gombok és a
  kurzor eltűntek, háromujjas koppintással nyílt overlayből visszakapcsolva
  a gombok visszatértek (MOUSE újra bekapcsolható).
  **Minden gomb mindig látható (virtuális egér nélkül is):** címképernyőn,
  pause menüben és inventoryban a bal felső menüsor (DEBUG, CHAT, KEYBOARD,
  TAB, 3RD), a fent középen lévő fogaskerék, a jobb felső MOUSE, valamint a
  bal alsó 3×3 D-pad és a jobb alsó JUMP is látszik (grab módban
  ugyanígy); pause menüben a GUI gomb visszalép grab módba, az inventoryt a
  GUI zárja, a fogaskerék a menüpanelt nyitja („Log output” → launcher
  overlay „Vissza a játékhoz” gombbal, „Send custom keycode” → a Pojav-os
  keycode-lista, „Quick settings” → jobb oldali Quick settings panel,
  „Custom controls” → szerkesztő); a MOUSE bekapcsolva pause menüben is
  megjeleníti a kurzort
  (a gomb fekete marad), kikapcsolva a kurzor eltűnik.
  **HUD-elrendezés (pontos PojavLauncher-másolat, image-6):** az emulátoron
  (1600×720) a címképernyőn a bal felül DEBUG/CHAT/KEYBOARD/TAB + 3RD, a
  fent középen lévő fogaskerék, a jobb felül MOUSE, valamint a bal alsó
  3×3-as D-pad (PRI/▲/SEC, ◀/◇ SNEAK/▶, GUI/▼/INV) és a jobb alsó JUMP a
  `⬛` ikonnal látszik (minden felirat fehér, a gombok 30% feketék); a
  fogaskerékre koppintva a jobb oldali 198u-os panel nyílik (Log output /
  Send custom keycode / Quick settings / Custom controls, 14u fehér szöveg),
  a bal oldalra koppintva záródik, a HUD közben látható marad; a „Send
  custom keycode” dialógus sötét, fehér címmel és görgethető listával
  (UNKNOWN, HOME, BACK, 0–9, … DPAD_LEFT, DPAD_RIGHT, A–Z, … AT, PLUS,
  PAGE_UP, PAGE_DOWN, ESCAPE, … F1–F12, NUM_LOCK, NUMPAD_*, mint a
  PojavLauncherben); a MOUSE bekapcsolva a kurzort jeleníti meg (a gomb
  fekete marad), a fogaskerék a menüpanelt nyitja (a bal oldalra koppintva
  záródik), a „Log output” pedig a launcher overlayt.
  **Képernyő-billentyűzet:** a KEYBOARD gombra az IME megnyílik, a gomb teal
  „ON” lesz, a játék teljes méretű marad; a beírt szöveg („hello”, „test
  123”) nagy félkövér sávban látszik a tetején; a chatben a backspace töröl,
  az Enter elküldi (`<Player> test 123`) és bezárja az IME-t, a sáv eltűnik.
  Back → az IME elrejt, a sáv eltűnik, a KEYBOARD vissza
  30% fekete; a játékra húzás nyitott billentyűzet mellett nem veszi el a
  fókuszt; KEYBOARD újra → zárás. Gyors ki/be/ki kapcsolásnál (400–600 ms)
  az IME nyitva marad és az állapot nem áll vissza tévesen (a régi kapcsolat
  késve érkező `closeConnection`-je nem számít zárásnak).
  **HUD-hotbar koppintás:** grab módban, virtuális egér nélkül a képernyő alján
  lévő hotbar 4., 9. és 1. slotjára koppintva rendre a 4., 9. és 1. slot lett
  kiválasztva (a kijelölő keret odaugrott, a slotban lévő 3 dirt megmaradt,
  nem történt blokklerakás/törés); a hotbarról induló húzás
  elforgatta a kamerát, a slot maradt. Emulált egérrel (MOUSE be) koppintva a
  6. és 9. slotra a 6. és 9. lett kiválasztva, húzásra nézés; MOUSE nélkül a
  pause menüben és az inventoryban a hotbar helyére koppintva a slot nem
  változott (9. maradt); PC módban a hotbarra koppintás a 2. slotot választotta,
  a hotbarról induló húzás nézett és a slot maradt.
- **Emulátor RAM-megjegyzés:** a launcher alap RAM-ja 4096 MB
  (`settings.rs::default_ram`), ami a 2 GB-os AVD-n világ betöltésekor
  kernel OOM-killert okoz. Emulátoron a `files/settings.json`-ban
  `ramMb: 1024` kell (camelCase JSON); ezzel a világ betölt. Kis RAMú
  telefonon is érdemes a launcherben csökkenteni.

## Fiókkezelés (FIÓKOK)

A Játék fül **FIÓKOK** szekciója a `settings.json` `profiles` listáját
jeleníti meg kártyákként. Minden kártyán ott van a név, a típus („Offline fiók
(helyi)” / „Microsoft-fiók (online)”), az aktív fiókon zöld **AKTÍV** jelvény és
kiemelt keret, valamint a műveletek:

- **Kiválaszt (váltás):** az inaktív fiókon. Beállítja a `selectedProfile`-t,
  elmenti a beállításfájlt, és üzenet jelzi: „Kiválasztott fiók: <név>”.
- **Átnevezés:** csak offline fiókon (a Microsoft-fiók neve a Microsoft
  profiljából jön). Inline szerkesztő nyílik előtöltött névvel, „Mentés” /
  „Mégse” gombokkal; ha az átnevezett fiók volt az aktív, a `selectedProfile`
  is átneveződik.
- **Törlés:** inline megerősítés („Biztosan törlöd a(z) „<név>” fiókot?”;
  Microsoft-fióknál külön figyelmeztetés, hogy a mentett tokenek is törlődnek).
  Ha az aktív fiókot törölted, az első maradék fiók lesz kiválasztva; ha nem
  marad más, automatikusan egy `Player` offline fiók jön létre. Ha a törölt
  fiók nem az aktív volt, a kiválasztás marad.
- **+ Új offline fiók:** inline űrlap („ÚJ OFFLINE FIÓK” kártya) névmezővel,
  „Hozzáadás” / „Mégse” gombokkal; az új fiók rögtön kiválasztódik.
- **Microsoft-fiók hozzáadása:** elindítja a `MicrosoftLoginActivity`
  bejelentkező képernyőt (lásd lent).

A név ellenőrzése: trim után nem lehet üres, legfeljebb 32 karakter, és nem
lehet ütközés másik fiókkal (offline névnél „Már van ilyen nevű fiók: <név>.”,
Microsoft-fióknál „Ez a név egy Microsoft-fiókhoz tartozik. Válassz másik
nevet.”). Az űrlapok `importantForAutofill = NO` beállításúak, hogy az Android
automata kitöltése ne írjon be véletlen nevet. A fióklista csak akkor épül újra,
ha a tartalma (kiválasztott fiók, profilok, szerkesztő/megerősítő/űrlap
állapot) változik, így gépelés közben nem veszik el a fókusz. A beállítások a
`NativeBridge.saveSettings`-szel, háttérszálon mentődnek.

## Microsoft-fiók bejelentkezés

A launcher a PojavLauncher-féle Microsoft-hitelesítést használja, hogy online
szerverekre és Realmekre is be lehessen lépni:

- **Bejelentkezés a főmenüből:** Játék fül → **FIÓKOK** → „Microsoft-fiók
  hozzáadása”. A `MicrosoftLoginActivity` egy WebView-ban a Microsoft
  hivatalos `login.live.com/oauth20_authorize.srf` oldalát tölti be (Live SDK
  `client_id=00000000402b5328`, `scope=service::user.auth.xboxlive.com::MBI_SSL`,
  `redirect_url=https://login.live.com/oauth20_desktop.srf`). A sütiket a
  folyamat indítása előtt törli (`CookieManager.removeAllCookies`), ahogy a
  Pojav is. A jelszó csak a Microsoft oldalán megy be, a launcher nem látja.
- **Átirányítás elkapása:** a `WebViewClient.shouldOverrideUrlLoading`
  (mindkét overload) figyeli a `ms-xal-00000000402b5328://` sémát és a
  `login.live.com/oauth20_desktop.srf` címet; innen olvassa ki a `code`-ot
  (vagy az `error` / `error_description` / `res=cancel` értéket).
- **Tokenlánc (Rust, `launcher-core/src/microsoft.rs`):** a `code`-ot a
  `NativeBridge.microsoftLogin(code)` (JNI: `nativeMicrosoftLogin`) adja át a
  magnak, amely háttérszálon végigviszi: MSA `oauth20_token.srf`
  (`grant_type=authorization_code`, később `refresh_token`) → Xbox Live
  `user.auth.xboxlive.com/user/authenticate` (RPS, nyers MSA access token) →
  XSTS `xsts.auth.xboxlive.com/xsts/authorize` (`SandboxId=RETAIL`,
  `RelyingParty=rp://api.minecraftservices.com/`) → Minecraft
  `authentication/login_with_xbox` (`XBL3.0 x=<uhs>;<xsts>`) →
  `GET minecraft/profile` (Bearer) → játékosnév + UUID. Az XSTS `XErr`
  kódokat magyar üzenetekre fordítja (nincs Xbox-profil, régió, felnőttkorú-
  ellenőrzés, gyermekfiók); a 404-es profil (nincs megvásárolt Minecraft)
  külön hibaüzenetet kap.
- **Profil mentése:** a `profiles` tömbbe `type: "Microsoft"` bejegyzés kerül
  (`name`, `uuid`, `accessToken`, `refreshToken`, `xuid`, `expiresAt`
  camelCase mezőkkel), és ez lesz a kiválasztott profil. Azonos nevű régi
  profilt lecserél; offline profil nem veheti át Microsoft-fiók nevét (hiba:
  „Ez a név egy Microsoft-fiókhoz tartozik…”). A bejelentkezés után a fiók a
  FIÓKOK listában „Microsoft-fiók (online)” kártyaként jelenik meg, és aktív
  lesz (a váltás/törlés a fiókkezelés szabályai szerint működik).
- **Indítás:** Microsoft-profilnál a játék `--uuid`, `--accessToken`, `--xuid`
  és `--userType msa` argumentumokat kap (offline profilnál marad az offline
  UUID és a `legacy`). Az indítás előtt (a tervnézetben és a tényleges
  indításkor is) a `prepare_launch` megnézi az `expiresAt`-et: ha a token
  lejárt vagy 5 percen belül lejár, a mentett refresh tokennel megújítja a
  teljes láncot és elmenti az új tokeneket; hiba esetén magyar üzenet jelzi,
  hogy újra kell bejelentkezni. A tokenek csak a `files/settings.json`-ban
  vannak, a naplóba nem kerülnek.
- **Tesztelés:** egységtesztek helyi mock HTTP-szerverrel (teljes lánc,
  refresh, XSTS 401 gyermekfiók, 404 profil, üres kód; `cargo test`),
  emulátoron és Redmi 9C-n a bejelentkező oldal betöltése, Vissza/Mégse,
  a terv `msa` argumentumai ellenőrizve; lejárt (hamis) refresh tokennel a
  hibaüzenet is megjelenik. A fiókkezelés (hozzáadás, átnevezés, váltás,
  törlés megerősítéssel és megszakítással, névütközés, utolsó fiók törlése →
  Player, Microsoft-fiók kártya és törlése) emulátoron, az új képernyő pedig a
  Redmi 9C-n is ellenőrizve.

## Korlátok (M2 3. lépés)

- **Képernyő-billentyűzet korlátai:** nyitott IME mellett a billentyűzet a
  képernyő alsó részét (a Minecraft chat-sorát és a jobb alsó JUMP gombot)
  takarja – ezért van a nagy előnézeti sáv a tetején, és a bal felső gombok
  (KEYBOARD, CHAT, DEBUG, TAB, 3RD, MENU) nyitott billentyűzetnél is
  elérhetők. A billentyűzet zárását a `closeConnection` és API 30+ a
  WindowInsets adja; API 30 alatt csak a kapcsolat bontása jelzi, ha a
  billentyűzet magától bezárul (ilyenkor a sáv a következő nyitásig
  megmaradhat). A beírt szöveg a Minecraft chatjébe a KEYBOARD/CHAT gombokkal
  (vagy a `T` billentyűvel) nyitott chatben megy; a játék chat-sora és a
  sáv is a szöveget mutatja.
- **Képernyős vezérlő:** a gombok a fogaskerék → „Custom controls”
  szerkesztőben átszabhatók (húzás, méret, szín, billentyűkód, törlés,
  sub-gombok, joystick; lásd fent). Az API 30-as AVD a PC egerét érintésként
  adja át, ezért ott az egérrel húzva lehet nézni, kattintással ütni; igazi
  PC-s egeret (hover, nyomvatartás nélküli nézés, görgő) csak `SOURCE_MOUSE`
  eszközön (USB/Bluetooth egér, vagy olyan emulátor) ad.
- **Emulált egér korlátai:** a MOUSE gomb csak be-/kikapcsolni tudja (nem
  perzisztens, újraindítás után kikapcsolt állapotban indul); görgő nincs
  (hotbar slotváltásra a HUD-hotbar koppintása vagy hardver 1–9 billentyű való),
  jobb gombot csak koppintással
  (két ujj) lehet, tartani nem; a kurzornyíl nem-grab módban a saját rétegben
  rajzolódik, a játék kurzorpozícióját a `sendCursorPos` adja. A hosszú
  nyomás küszöbe alapból 300 ms (a Quick settings „Trigger long press
  delay” csúszkájával 100–1000 ms között állítható), a koppintásé szintén
  300 ms.
- **Quick settings panel (tesztelt):** az emulátoron a panel pixelekre
  egyezik a PojavLauncherével (panel x 1009..1568, y 24..695, cím
  1027,54..1300,95, elválasztó 111–112. sor, CANCEL 1050..1153, OK
  1460..1494, kapcsolók 1466..1505/261..300 és 453..492). A giroszkóp
  bekapcsolásakor az Invert X/Y és a sensitivity sorok megjelennek, a
  `sensorservice` a csomaghoz aktív `Game Rotation Vector` kapcsolatot mutat;
  a Disable gestures bekapcsolva elrejti a delay csúszkát; a csúszkák
  élőben működnek (pl. 45%-os felbontásnál a játék alacsonyabb
  felbontáson renderel, Mouse Speed 185%-nál az érték azonnal változik);
  OK után a `shared_prefs/mvp_prefs.xml`-ben `quick_resolution=45` maradt és
  újranyitáskor a panel 45%-ot mutat, a játék skálázva marad; CANCEL és
  Back után a megnyitáskori értékek (100%, 300 ms, gyro ki) álltak vissza.
  A Redmi 9C-n (nincs giroszkóp) a gyro kapcsoló rejtve van. A gesztusok
  kikapcsolása grab módban (világban) működik, azt a világban külön kell
  ellenőrizni; nem-grab módban (menükben) a virtuális egér viselkedése nem
  változik.
- GLES2-only eszközön (pl. `GLESDynamicVersion=off` AVD) a GL4ES GLES2
  módban nem tudja lefordítani a Minecraft 1.19.4 GLSL 150 `texture()`
  shaderjeit; ilyenkor az emulátort `-feature GLESDynamicVersion`-nal kell
  indítani (vagy GLES3-as készülék kell).
- A telefonos teszt a Redmi 9C-n (Android 11, armeabi-v7a) is megtörtént;
  a részletes ellenőrzések többsége emulátoron (x86_64) készült.
- **Microsoft-fiók:** a bejelentkezés a Microsoft hivatalos oldalán
  (WebView) történik, a PojavLauncher Live SDK-s folyamatával. Valódi
  Microsoft-fiókkal a teljes bejelentkezést még nem teszteltük; a tokenlánc
  egységtesztekkel (helyi mock-szerver), a bejelentkező oldal betöltése és a
  Vissza/Mégse pedig emulátoron és Redmi 9C-n ellenőrizve. Csak olyan
  Microsoft-fiókkal működik, amelyhez tartozik Minecraft: Java Edition
  profil. Offline módban továbbra is az offline profil használható.
- Az auto-join csak 1.20 / 1.20.1 esetén kerül a játék argumentumai közé.
- Csak a fenti három Minecraft-verzió támogatott.
- A build `debug` APK; release aláírás/optimalizáció még nincs.
