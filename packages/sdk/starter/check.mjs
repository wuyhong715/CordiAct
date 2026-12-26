import { strict as assert } from "node:assert";
import { harness } from "@cordiact/testkit";
import plugin from "./plugin.mjs";

const test = await harness(plugin, {
  perform(operation, key) {
    assert.deepEqual(operation, { kind: "search", path: ".", query: "TODO" });
    return {
      id: key,
      status: "ok",
      value: {
        matches: [{ path: "notes.md", line: 3, text: "TODO: add tests" }],
        skipped: 1,
      },
    };
  },
});
assert.match(await test.run("markers"), /notes\.md:3.*TODO.*\n部分内容未检索/u);
assert.equal(test.operations.length, 1);
await test.dispose();
assert.equal(test.actions.size, 0);

const denied = await harness(plugin);
assert.match(await denied.run("markers"), /Not configured/);
await denied.dispose();
