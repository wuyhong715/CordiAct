#!/usr/bin/bash
set -euo pipefail

cd /workspace
mkdir -p fixture-home
export HOME="$PWD/fixture-home"
export GIT_CONFIG_NOSYSTEM=1 NPM_CONFIG_UPDATE_NOTIFIER=false TZ=UTC

mkdir development-project
cd development-project
git init --quiet --initial-branch=main
git config user.name "CordiAct fixture"
git config user.email "fixture@cordiact.invalid"

cat > CMakeLists.txt <<'EOF'
cmake_minimum_required(VERSION 3.20)
project(WorkspaceProof LANGUAGES C CXX)
enable_testing()
add_executable(workspace-probe value.c main.cpp)
add_test(NAME workspace-value COMMAND workspace-probe)
EOF
cat > value.c <<'EOF'
int value(void) {
    return 1;
}
EOF
cat > main.cpp <<'EOF'
#include <iostream>

extern "C" int value(void);
int main() {
    std::cout << value() << '\n';
    return value() == 2 ? 0 : 1;
}
EOF
git add CMakeLists.txt value.c main.cpp
git -c commit.gpgSign=false commit --quiet -m "Fixture baseline"
patch --batch -p1 <<'EOF'
--- a/value.c
+++ b/value.c
@@ -1,3 +1,3 @@
 int value(void) {
-    return 1;
+    return 2;
 }
EOF
git diff --check
test "$(git diff --name-only)" = value.c

cmake -S . -B build -G Ninja
cmake --build build --parallel 1
ctest --test-dir build --output-on-failure
test "$(make --version | sed -n '1p' | cut -d ' ' -f 1-2)" = "GNU Make"
command -v gdb >/dev/null
command -v gdbserver >/dev/null
command -v strace >/dev/null

# Run pip bootstrapping separately so failures expose its stderr in device reports.
python3 -m venv --without-pip .venv
(cd .venv && bin/python -m ensurepip --upgrade --default-pip)
.venv/bin/python -c 'from pathlib import Path; assert "return 2" in Path("value.c").read_text()'

cat > package.json <<'EOF'
{"name":"cordiact-fixture","description":"Offline Node.js verification","private":true,"scripts":{"test":"node workspace.test.cjs"}}
EOF
cat > workspace.test.cjs <<'EOF'
const assert = require("node:assert/strict");
const { readFileSync } = require("node:fs");
assert.equal(process.versions.node.split(".")[0], "24");
assert.match(readFileSync("value.c", "utf8"), /return 2/);
EOF
npm --offline --silent test

cat > WorkspaceProof.java <<'EOF'
import java.nio.file.Files;
import java.nio.file.Path;

class WorkspaceProof {
    public static void main(String[] args) throws Exception {
        if (Runtime.version().feature() != 21 || !Files.readString(Path.of("value.c")).contains("return 2")) {
            throw new AssertionError("Offline Java fixture failed");
        }
    }
}
EOF
java_limits=(-XX:ActiveProcessorCount=2 -XX:CompressedClassSpaceSize=48m -XX:ReservedCodeCacheSize=64m -Xms16m -Xmx128m)
compiler_limits=()
for limit in "${java_limits[@]}"; do
    compiler_limits+=("-J$limit")
done
javac "${compiler_limits[@]}" WorkspaceProof.java
java "${java_limits[@]}" WorkspaceProof
printf '%s\n' 'cordiact-offline-development-ok'
