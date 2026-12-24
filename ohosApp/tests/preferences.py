"""Run the OHOS preference provider on the JVM with a counted file writer."""
from pathlib import Path
from tempfile import TemporaryDirectory
from subprocess import run
import os
from kotlin_host import cp, root

sources = [
    root / "core/src/ohosMain/kotlin/io/legado/app/help/config/OhosPreferenceProvider.kt",
    root / "data/src/commonMain/kotlin/io/legado/app/help/config/PreferenceProvider.kt",
    root / "foundation/src/commonMain/kotlin/io/legado/app/constant/PreferKey.kt",
]
stubs = {
    "Log": """package io.legado.app.constant
object AppLog { fun put(msg: String, e: Throwable): Unit = throw e }""",
    "Locks": """package kotlinx.atomicfu.locks
class SynchronizedObject
inline fun <T> synchronized(lock: Any, block: () -> T) = kotlin.synchronized(lock, block)""",
    "Dispatcher": """package io.legado.app.help.coroutine
val IoDispatcher = kotlinx.coroutines.Dispatchers.IO""",
    "Dirs": """package io.legado.app.help.file
object AppFilesDirs { fun get() = this; val filesDir = "." }""",
    "File": """package io.legado.app.utils
typealias File = java.io.File""",
    "Test": """package io.legado.app.help
import io.legado.app.constant.PreferKey
import io.legado.app.help.config.OhosPreferenceProvider

@Volatile var writes = 0
var fail = false
fun writeTextAtomically(path: String, text: String): Boolean {
    if (fail) return false
    java.io.File(path).writeText(text)
    writes++
    return true
}
fun main() {
    val key = PreferKey.autoReadSpeed
    val prefs = OhosPreferenceProvider()
    var events = 0
    prefs.addPreferenceChangeListener { events++ }
    check(prefs.setForeground(true))
    repeat(500) { prefs.putInt(key, it) }
    check(events == 500 && prefs.getInt(key, -1) == 499 && writes == 0)
    repeat(100) { if (writes == 0) Thread.sleep(20) }
    check(writes == 1 && OhosPreferenceProvider().getInt(key, -1) == 499)
    prefs.putInt(key, 500)
    check(prefs.setForeground(false) && writes == 2)
    prefs.putInt(key, 501)
    check(writes == 3)
    prefs.setForeground(true)
    prefs.putInt(key, 502)
    prefs.putString("account", "saved")
    check(writes == 4 && OhosPreferenceProvider().getInt(key, -1) == 502)
    prefs.remove(key)
    check(writes == 5 && !OhosPreferenceProvider().contains(key))
    fail = true
    prefs.putInt(key, 503)
    check(!prefs.setForeground(false))
    fail = false
    prefs.putInt(key, 503)
    Thread.sleep(350)
    check(writes == 6 && OhosPreferenceProvider().getInt(key, -1) == 503)
    println("PASS preference batching and recovery")
}""",
}
with TemporaryDirectory() as tmp:
    for name, code in stubs.items():
        src = Path(tmp) / (name + ".kt")
        src.write_text(code)
        sources.append(src)
    run(["java", "-cp", cp, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib",
         "-no-reflect", "-classpath", cp, "-d", "test.jar", *sources], cwd=tmp, check=True)
    run(["java", "-cp", cp + os.pathsep + "test.jar", "io.legado.app.help.TestKt"], cwd=tmp, check=True)
