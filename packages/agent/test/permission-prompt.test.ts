import { describe, expect, it } from "vitest";
import { modelInfo } from "../src/assets.ts";
import { permissionText } from "../src/loop/permission-prompt.ts";
import type { Settings, SessionOptions } from "../src/types.ts";

const model = modelInfo("gpt-5.5");
const options = { interactive: true } as SessionOptions;
function settings(roots: string[] = []) {
  return {
    sandbox: "workspace-write",
    approval: "on-request",
    permissions: {
      writable_roots: roots,
      rules: [
        { access: "deny", target: { path: "/work/private" } },
        { access: "deny", target: { path: "/work/private" } },
        { access: "deny", target: { glob: "/work/**/hidden" } },
        { access: "read", target: { path: "/other/read" } },
      ],
    },
  } as Settings;
}
describe("resolved permission instructions", () => {
  it("renders unique sorted paths literally and cannot substitute template matches", () => {
    const content = permissionText(
      settings(["/work", "/tmp/$&", "/work"]),
      options,
      model,
    );
    expect(content).toContain("The writable roots are `/tmp/$&`, `/work`.");
    expect(content.match(/- path `\/work\/private`/g)).toHaveLength(1);
    expect(content).toContain("- glob `/work/**/hidden`");
    expect(content).not.toContain("/other/read");
  });
  it("omits unsafe names and whole entries beyond the shared UTF-8 byte budget", () => {
    const content = permissionText(
      settings(["/" + "字".repeat(11000), "/ok", "/z\nbad"]),
      options,
      model,
    );
    expect(content).toContain("The writable root is `/ok`.");
    expect(content).not.toContain("字");
    expect(content).not.toContain("bad");
    expect(content).toContain("Additional permission paths/globs are omitted");
    expect(content).toContain("All restrictions still apply");
  });
  it("keeps paths out of the prompt when no execution environment is selected", () => {
    const value = permissionText(
      settings(["/work"]),
      { ...options, noEnvironment: true },
      model,
    );
    expect(value).not.toContain("/work");
    expect(value).toContain("workspace-write");
  });
  it("honors empty catalog messages for the independent audit model", () => {
    const value = permissionText(
      { sandbox: "read-only", approval: "never" } as Settings,
      options,
      modelInfo("codex-auto-review"),
    );
    expect(value).toBe("");
  });
  it("keeps the selected reviewer policy visible in exec mode", () => {
    const c = settings();
    const value = permissionText(c, { ...options, interactive: false }, model);
    expect(value).toContain("Escalation Requests");
    expect(
      permissionText(
        { ...c, approval: "never" },
        { ...options, interactive: false },
        model,
      ),
    ).toContain("Approval policy is currently never");
  });
});
