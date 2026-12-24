"""Compare the previous JSON tree with the OHOS list encoder on synthetic rows."""
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory
import os
import sqlite3
import re
from kotlin_host import root, cache, cp

dao = (root / "data/src/commonMain/kotlin/io/legado/app/data/dao/BookChapterDao.kt").read_text()
exports = (root / "ui/src/ohosMain/kotlin/io/legado/app/napi/LegadoNativeExports.kt").read_text()
sql = re.search(r'@Query\("([^"]+)"\)\s+suspend fun getChapterEntries', dao)[1]
db = sqlite3.connect(":memory:")
db.execute("CREATE TABLE chapters (bookUrl TEXT, `index` INTEGER, title TEXT, url TEXT, extra TEXT)")
db.executemany("INSERT INTO chapters VALUES (?,?,?,?,?)", [
    ("a", 5, "five", "/5", "unused"), ("b", 1, "other", "", ""), ("a", 0, "", "", "")])
assert db.execute(sql, {"bookUrl": "a"}).fetchall() == [(0, "", ""), (5, "five", "/5")]
assert not db.execute(sql, {"bookUrl": "missing"}).fetchall()
plugin = next(cache.glob("*/*/*/*/kotlin-serialization-compiler-plugin-embeddable-2.4.21-*.jar"))
model = dao[dao.index("@kotlinx.serialization.Serializable"):dao.index("@Dao")]
encoder = exports[exports.index("private suspend fun <T> encodeBridgeList"):exports.index("private class InvalidSourceJson")]
with TemporaryDirectory() as tmp:
    test = Path(__file__).with_name("Lists.kt").read_text()
    Path(tmp, "Lists.kt").write_text(test + "\n" + model + encoder)
    run(["java", "-cp", cp, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "-no-stdlib",
         "-no-reflect", "-classpath", cp, f"-Xplugin={plugin}", "-d", "test.jar", "Lists.kt"],
        cwd=tmp, check=True)
    run(["java", "-Xmx512m", "-cp", cp + os.pathsep + "test.jar", "ListsKt"], cwd=tmp, check=True)
