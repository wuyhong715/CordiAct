import type { Parameters, Plugin } from "@cordiact/sdk";

export const changes: Plugin = {
  id: "checkpoints",
  activate(ctx) {
    ctx.action({
      id: "changes",
      title: "文件变更",
      description: "查看本会话最近 24 次受控写入，或用 /changes 编号 查看差异",
      async run(t) {
        const key = t.prompt.trim();
        const r = await t.perform(
          "changes",
          key ? { kind: "changes", checkpoint: key } : { kind: "changes" },
        );
        if (r.status !== "ok") return r.error ?? r.status;
        if (key) {
          const diff = String(r.value.diff || "空文件");
          return [
            String(r.value.path),
            r.value.can_restore
              ? `/restore ${key}  可提议恢复之前的内容`
              : "新建文件，没有旧版本。",
            diff,
          ].join("\n");
        }
        const entries = r.value.checkpoints;
        if (!Array.isArray(entries) || !entries.length)
          return "本会话还没有通过文件工具提交的变更。命令和外部工具的修改不在此列。";
        const rows = entries.map((c) => {
          const item = c as Parameters;
          return `${String(item.id).slice(0, 12)}  ${item.can_restore ? "编辑" : "新建"}  ${item.path}`;
        });
        return [
          "本会话的受控写入，从新到旧",
          ...rows,
          "",
          "/changes 编号  查看差异",
          "/restore 编号  按当前权限恢复编辑前的内容",
          "只记录文件工具已提交的操作。命令、外部工具和手动改动不在此列。",
        ].join("\n");
      },
    });
    ctx.action({
      id: "restore",
      title: "恢复文件",
      description: "/restore 变更编号，核对反向差异后恢复一个文件",
      async run(t) {
        if (t.mode !== "code")
          return "需要执行模式。先用 /changes 核对变更，再用 /code 切换模式。";
        const checkpoint = t.prompt.trim();
        if (!/^[0-9a-f]{12,32}$/i.test(checkpoint))
          return "用法 /restore 变更编号。使用 /changes 查看编号。";
        const r = await t.perform("restore", { kind: "restore", checkpoint });
        if (r.status !== "ok") return r.error ?? r.status;
        return `已恢复 ${r.value.path}，新变更编号 ${r.id.slice(0, 12)}。命令和外部操作没有回放。`;
      },
    });
  },
};
