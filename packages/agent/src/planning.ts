import type { Plugin } from "@cordiact/sdk";

// The host owns revisions. This plugin decides how to use a saved plan.
export const planning: Plugin = {
  id: "planning",
  requires: ["loop"],
  activate(ctx) {
    const loop = ctx.get("loop");
    ctx.action({
      id: "outline",
      title: "会话计划",
      description: "显示已保存的计划。使用 /edit-plan 修订",
      async run(turn) {
        const plan = turn.plan;
        if (!plan?.text)
          return "尚未保存计划。用 /set-plan 计划内容 保存，或在任务记录中编辑。";
        return `会话计划 · 第 ${plan.revision} 版\n${plan.text}\n\n/edit-plan  修订   /follow-plan  按此计划继续`;
      },
    });
    ctx.action({
      id: "follow-plan",
      title: "按计划继续",
      description: "把当前版本的计划提交给 Agent。仍遵守当前模式和逐项审批",
      async run(turn) {
        const plan = turn.plan;
        if (!plan?.text) return "请先用 /set-plan 保存计划。";
        const extra = turn.prompt.trim();
        await turn.progress(`使用会话计划第 ${plan.revision} 版`);
        return loop({
          ...turn,
          action: undefined,
          prompt: [
            `请按已保存的第 ${plan.revision} 版计划继续，遵守当前模式和审批。`,
            plan.text,
            extra && `本次补充\n${extra}`,
          ]
            .filter(Boolean)
            .join("\n\n"),
        });
      },
    });
  },
};
