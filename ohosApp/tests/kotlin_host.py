"""Locate the offline JVM compiler and libraries for OHOS host tests."""
from pathlib import Path
import os

root = Path(__file__).resolve().parents[2]
cache = Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle")) / "caches/modules-2/files-2.1"
jars = [
    "kotlin-compiler-embeddable-2.4.21", "kotlin-stdlib-2.4.21",
    "kotlin-script-runtime-2.4.21", "kotlin-reflect-2.4.21", "annotations-13.0",
    "kotlinx-coroutines-core-jvm-1.10.2", "kotlinx-serialization-core-jvm-1.8.1",
    "kotlinx-serialization-json-jvm-1.8.1",
]
cp = os.pathsep.join(str(next(cache.glob("*/*/*/*/" + name + ".jar"))) for name in jars)
