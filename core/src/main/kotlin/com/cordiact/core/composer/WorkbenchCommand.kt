package com.cordiact.core.composer

enum class WorkbenchCommand(val verb: String, val description: String, val usage: String = "") {
    HELP("help", "查看可用指令"),
    NEW("new", "新建会话"),
    RESUME("resume", "打开已有会话"),
    FORK("fork", "从当前会话创建分支"),
    STATUS("status", "查看会话状态"),
    TASKS("tasks", "查看后台任务"),
    GOAL("goal", "管理工作区目标", "[目标描述|pause|resume|done]"),
    GOAL_VIEW("目标", "查看工作区目标"),
    STOP("stop", "中断当前回合"),
    MODEL("model", "选择模型", "[模型 ID]"),
    PLAN("plan", "切换计划模式", "[on|off]"),
    COMPACT("compact", "压缩对话上下文"),
    DIFF("diff", "查看项目改动"),
    REVIEW("review", "审查改动");

    val invocation get() = "/$verb"

    companion object {
        fun fromVerb(verb: String) = entries.firstOrNull { it.verb == verb.lowercase() }

        fun parse(text: String): Pair<String, String>? {
            val line = text.trim()
            if (!line.startsWith('/')) return null
            val word = line.takeWhile { !it.isWhitespace() }
            val separator = word.indexOfAny(charArrayOf(':', '：'))
            if (separator > 0 && word.substring(1, separator) == GOAL_VIEW.verb) {
                return GOAL_VIEW.verb to line.substring(separator + 1).trim()
            }
            return word.drop(1) to line.drop(word.length).trim()
        }
    }
}
