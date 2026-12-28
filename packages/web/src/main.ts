type View = "chat" | "plugins" | "history" | "help";
type IconName =
  | "activity"
  | "arrow-up"
  | "blocks"
  | "book"
  | "check"
  | "chevron-down"
  | "chevron-right"
  | "clock"
  | "code"
  | "folder"
  | "grid"
  | "help"
  | "lock"
  | "message"
  | "plus"
  | "plug"
  | "refresh"
  | "search"
  | "settings"
  | "shield"
  | "spark"
  | "terminal"
  | "x";

interface Session {
  id: string;
  title: string;
  branch: string;
  time: string;
  active?: boolean;
}

interface PluginCard {
  id: string;
  name: string;
  description: string;
  source: string;
  version: string;
  scope: string;
  tools: number;
  enabled: boolean;
  verified: boolean;
  accent: "mint" | "blue" | "amber";
}

interface ChatMessage {
  role: "user" | "assistant";
  text: string;
  time: string;
  kind?: "normal" | "approval";
}

interface Bridge {
  request?: (
    method: string,
    params?: Record<string, unknown>,
  ) => Promise<unknown>;
  subscribe?: (
    listener: (event: {
      method: string;
      params: Record<string, unknown>;
    }) => void,
  ) => () => void;
}

declare global {
  interface Window {
    cordiact?: Bridge;
  }
}

const sessions: Session[] = [
  {
    id: "main",
    title: "整理 auth 中间件的错误边界",
    branch: "main",
    time: "刚刚",
    active: true,
  },
  {
    id: "search",
    title: "搜索 webhook 重试逻辑",
    branch: "feat/webhooks",
    time: "12 分钟前",
  },
  {
    id: "tests",
    title: "补全 workspace 测试",
    branch: "test/workspace",
    time: "昨天",
  },
];

const plugins: PluginCard[] = [
  {
    id: "project-context",
    name: "Project Context",
    description:
      "自动读取项目约定、目录说明和近期变更，保持每个回合的上下文稳定。",
    source: "bundled / cordiact",
    version: "0.4.0",
    scope: "只读 · 项目级",
    tools: 3,
    enabled: true,
    verified: true,
    accent: "mint",
  },
  {
    id: "test-first",
    name: "Test First",
    description: "把测试计划、失败输出和回归结果串到同一条会话时间线。",
    source: "local marketplace",
    version: "0.1.0",
    scope: "读写 · 工作区",
    tools: 5,
    enabled: true,
    verified: true,
    accent: "blue",
  },
  {
    id: "release-notes",
    name: "Release Notes",
    description: "从已完成的变更生成可审阅的发布摘要，默认只读。",
    source: "community / cordiact-labs",
    version: "0.2.1",
    scope: "只读 · 会话级",
    tools: 2,
    enabled: false,
    verified: false,
    accent: "amber",
  },
];

const messages: ChatMessage[] = [
  {
    role: "user",
    text: "请检查 auth 中间件的错误边界，先给我一个小范围计划。",
    time: "10:42",
  },
  {
    role: "assistant",
    text: "我会先查看入口和现有测试，再确认错误类型是否在 HTTP、日志和重试层保持一致。先从两个文件开始，不会修改代码。",
    time: "10:42",
  },
  {
    role: "assistant",
    text: "我已经定位到 `src/auth/middleware.ts` 和 `src/auth/middleware.test.ts`。计划是补一条过期凭证用例，再把上游错误映射限制在边界层。",
    time: "10:43",
  },
  {
    role: "assistant",
    kind: "approval",
    text: "需要你的确认后执行测试命令",
    time: "10:44",
  },
];

const state = {
  view: "chat" as View,
  composer: "",
  messages: [...messages],
  plugins: plugins.map((plugin) => ({ ...plugin })),
  selectedSession: "main",
  connected: true,
};
let bridgeConnected = false;

function icon(name: IconName, size = 18) {
  const paths: Record<IconName, string> = {
    activity: '<path d="M3 12h3l2-7 4 14 2-7h7"/>',
    "arrow-up": '<path d="m5 12 7-7 7 7M12 5v14"/>',
    blocks:
      '<rect x="4" y="4" width="6" height="6" rx="1"/><rect x="14" y="4" width="6" height="6" rx="1"/><rect x="4" y="14" width="6" height="6" rx="1"/><rect x="14" y="14" width="6" height="6" rx="1"/>',
    book: '<path d="M5 4h11a3 3 0 0 1 3 3v13H8a3 3 0 0 0-3 3z"/><path d="M5 4v16a3 3 0 0 1 3-3h11"/>',
    check: '<path d="m5 12 4 4L19 6"/>',
    "chevron-down": '<path d="m6 9 6 6 6-6"/>',
    "chevron-right": '<path d="m9 6 6 6-6 6"/>',
    clock: '<circle cx="12" cy="12" r="8"/><path d="M12 8v4l3 2"/>',
    code: '<path d="m8 9-4 3 4 3M16 9l4 3-4 3M14 5l-4 14"/>',
    folder: '<path d="M3 6h7l2 2h9v10H3z"/>',
    grid: '<rect x="4" y="4" width="6" height="6" rx="1"/><rect x="14" y="4" width="6" height="6" rx="1"/><rect x="4" y="14" width="6" height="6" rx="1"/><rect x="14" y="14" width="6" height="6" rx="1"/>',
    help: '<circle cx="12" cy="12" r="9"/><path d="M9.8 9a2.3 2.3 0 1 1 3.7 1.8c-1 .7-1.5 1.2-1.5 2.7M12 17h.01"/>',
    lock: '<rect x="5" y="10" width="14" height="10" rx="2"/><path d="M8 10V7a4 4 0 0 1 8 0v3"/>',
    message: '<path d="M4 5h16v11H8l-4 4z"/><path d="M8 9h8M8 13h5"/>',
    plus: '<path d="M12 5v14M5 12h14"/>',
    plug: '<path d="M9 7v5M15 7v5M6 12h12M8 12v2a4 4 0 0 0 8 0v-2M12 4v3"/>',
    refresh:
      '<path d="M20 11a8 8 0 0 0-14.7-3L3 11M4 5v6h6M4 13a8 8 0 0 0 14.7 3L21 13m0 6v-6h-6"/>',
    search: '<circle cx="10.8" cy="10.8" r="6.2"/><path d="m16 16 4 4"/>',
    settings:
      '<path d="M12 3v3M12 18v3M3 12h3M18 12h3M5.6 5.6l2.1 2.1M16.3 16.3l2.1 2.1M18.4 5.6l-2.1 2.1M7.7 16.3l-2.1 2.1"/><circle cx="12" cy="12" r="4"/>',
    shield:
      '<path d="M12 3 19 6v5c0 4.7-3 8-7 10-4-2-7-5.3-7-10V6z"/><path d="m9 12 2 2 4-4"/>',
    spark:
      '<path d="m12 3 1.6 5.4L19 10l-5.4 1.6L12 17l-1.6-5.4L5 10l5.4-1.6z"/>',
    terminal: '<path d="m5 7 5 5-5 5M12 17h7"/>',
    x: '<path d="m6 6 12 12M18 6 6 18"/>',
  };
  return `<svg width="${size}" height="${size}" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${paths[name]}</svg>`;
}

function escapeHtml(value: string) {
  return value.replace(
    /[&<>'"]/g,
    (char) =>
      ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", "'": "&#39;", '"': "&quot;" })[
        char
      ] ?? char,
  );
}

type Listener =
  NonNullable<Bridge["subscribe"]> extends (listener: infer L) => () => void
    ? L
    : never;

/** Same-origin browser bridge for the daemon-hosted workbench. Desktop shells
 * can inject window.cordiact and take precedence over this implementation. */
class LocalSocketBridge implements Bridge {
  readonly #listeners = new Set<Listener>();
  readonly #pending = new Map<
    string,
    { resolve: (value: unknown) => void; reject: (error: unknown) => void }
  >();
  readonly #queue: {
    method: string;
    params: Record<string, unknown>;
    resolve: (value: unknown) => void;
    reject: (error: unknown) => void;
  }[] = [];
  #socket?: WebSocket;
  #initialized = false;
  #next = 1;

  constructor() {
    this.#connect();
  }

  subscribe(listener: Listener) {
    this.#listeners.add(listener);
    return () => this.#listeners.delete(listener);
  }

  request(method: string, params: Record<string, unknown> = {}) {
    return new Promise<unknown>((resolve, reject) => {
      this.#queue.push({ method, params, resolve, reject });
      this.#flush();
    });
  }

  #connect() {
    if (typeof WebSocket === "undefined" || !location.host) return;
    const scheme = location.protocol === "https:" ? "wss:" : "ws:";
    const socket = new WebSocket(`${scheme}//${location.host}/ws`);
    this.#socket = socket;
    socket.onopen = () => {
      this.#send("initialize", {
        clientInfo: { name: "cordiact-web", version: "0.3.0-alpha.2" },
        capabilities: { experimentalApi: true },
      }).then(
        () => {
          this.#initialized = true;
          this.#flush();
        },
        () => socket.close(),
      );
    };
    socket.onmessage = (message) => this.#message(message.data);
    socket.onerror = () => undefined;
    socket.onclose = () => {
      if (this.#socket !== socket) return;
      this.#socket = undefined;
      this.#initialized = false;
      for (const pending of this.#pending.values())
        pending.reject(Error("CordiAct app-server disconnected"));
      this.#pending.clear();
      window.setTimeout(() => this.#connect(), 1000);
    };
  }

  #send(method: string, params: Record<string, unknown>) {
    const socket = this.#socket;
    if (!socket || socket.readyState !== WebSocket.OPEN)
      return Promise.reject(Error("CordiAct app-server is unavailable"));
    const id = "web-" + this.#next++;
    const result = new Promise<unknown>((resolve, reject) =>
      this.#pending.set(id, { resolve, reject }),
    );
    socket.send(JSON.stringify({ id, method, params }));
    return result;
  }

  #flush() {
    if (!this.#initialized) return;
    while (this.#queue.length) {
      const request = this.#queue.shift()!;
      void this.#send(request.method, request.params).then(
        request.resolve,
        request.reject,
      );
    }
  }

  #message(raw: unknown) {
    if (typeof raw !== "string") return;
    let value: unknown;
    try {
      value = JSON.parse(raw);
    } catch {
      return;
    }
    if (!value || typeof value !== "object" || Array.isArray(value)) return;
    const message = value as Record<string, unknown>;
    if (typeof message.method === "string") {
      const params =
        message.params && typeof message.params === "object"
          ? (message.params as Record<string, unknown>)
          : {};
      for (const listener of this.#listeners)
        listener({ method: message.method, params });
      return;
    }
    if (typeof message.id !== "string") return;
    const pending = this.#pending.get(message.id);
    if (!pending) return;
    this.#pending.delete(message.id);
    if (message.error && typeof message.error === "object")
      pending.reject(
        Error(
          String(
            (message.error as Record<string, unknown>).message ?? "RPC error",
          ),
        ),
      );
    else pending.resolve(message.result);
  }
}

if (
  !window.cordiact &&
  (location.protocol === "http:" || location.protocol === "https:")
)
  window.cordiact = new LocalSocketBridge();

function renderNavItem(
  view: View,
  label: string,
  item: View,
  iconName: IconName,
) {
  return `<button class="nav-item ${view === item ? "is-active" : ""}" data-view="${item}">${icon(iconName)}<span>${label}</span></button>`;
}

function renderSidebar() {
  const sessionRows = sessions
    .map(
      (
        session,
      ) => `<button class="session-row ${state.selectedSession === session.id ? "is-selected" : ""}" data-session="${session.id}">
        <span class="session-dot"></span><span class="session-copy"><strong>${session.title}</strong><small>${session.branch} · ${session.time}</small></span>
      </button>`,
    )
    .join("");
  return `<aside class="sidebar">
    <div class="brand"><div class="brand-mark">${icon("spark", 19)}</div><span>CordiAct</span><em>beta</em></div>
    <button class="new-session" data-new-session>${icon("plus")}<span>新建会话</span><kbd>⌘ K</kbd></button>
    <div class="side-label">工作区</div>
    <button class="workspace"><span class="workspace-icon">${icon("folder", 16)}</span><span>cordiact</span>${icon("chevron-down", 15)}</button>
    <div class="session-list">${sessionRows}</div>
    <div class="side-divider"></div>
    <nav class="main-nav" aria-label="主导航">
      ${renderNavItem(state.view, "工作台", "chat", "message")}
      ${renderNavItem(state.view, "任务记录", "history", "clock")}
      ${renderNavItem(state.view, "插件管理", "plugins", "blocks")}
      ${renderNavItem(state.view, "帮助与命令", "help", "help")}
    </nav>
    <div class="side-footer"><button class="account"><span class="avatar">W</span><span><strong>本地账户</strong><small>个人工作区</small></span>${icon("chevron-down", 15)}</button></div>
  </aside>`;
}

function renderTopbar() {
  const title =
    state.view === "plugins"
      ? "插件管理"
      : state.view === "history"
        ? "任务记录"
        : state.view === "help"
          ? "帮助与命令"
          : "工作台";
  return `<header class="topbar"><div class="breadcrumb"><span>${icon("folder", 16)}</span><span>cordiact</span>${icon("chevron-right", 14)}<strong>${title}</strong></div>
    <div class="top-actions"><span class="connection"><i class="status-dot ${state.connected ? "is-on" : "is-off"}"></i>${state.connected ? "已连接" : "离线"}</span><button class="icon-button" aria-label="设置">${icon("settings")}</button><button class="avatar-button">W</button></div></header>`;
}

function renderWelcome() {
  return `<div class="welcome"><div class="welcome-mark">${icon("spark", 26)}</div><p class="eyebrow">${state.selectedSession === "main" ? "主分支 · 本地工作区" : "本地工作区"}</p><h1>从一个清晰的任务开始</h1><p class="welcome-copy">描述你想完成的改动，CordiAct 会先理解项目，再和你一起推进。</p><div class="quick-actions">
    <button data-prompt="先概览这个项目的结构和最近的改动。"><span class="quick-icon mint">${icon("folder")}</span><span><strong>项目概览</strong><small>先了解当前工作区</small></span>${icon("chevron-right", 16)}</button>
    <button data-prompt="搜索与当前任务最相关的代码。"><span class="quick-icon blue">${icon("search")}</span><span><strong>搜索代码</strong><small>定位实现和测试</small></span>${icon("chevron-right", 16)}</button>
    <button data-prompt="阅读项目里的核心说明文件。"><span class="quick-icon amber">${icon("book")}</span><span><strong>阅读文件</strong><small>从上下文开始</small></span>${icon("chevron-right", 16)}</button>
  </div></div>`;
}

function renderMessage(message: ChatMessage) {
  if (message.kind === "approval") {
    return `<article class="message assistant approval-message"><div class="message-avatar assistant-avatar">${icon("spark", 15)}</div><div class="message-body"><div class="message-meta"><strong>CordiAct</strong><time>${message.time}</time></div><div class="approval-card"><div class="approval-heading"><span class="approval-icon">${icon("shield", 17)}</span><div><strong>${message.text}</strong><small>沙盒 · workspace_write · 需要一次确认</small></div></div><code>pnpm test --filter auth</code><div class="approval-actions"><button class="button primary" data-approve>允许执行</button><button class="button ghost" data-deny>拒绝</button><span class="approval-note">仅对当前回合生效</span></div></div></div></article>`;
  }
  const isUser = message.role === "user";
  return `<article class="message ${isUser ? "user" : "assistant"}"><div class="message-avatar ${isUser ? "user-avatar" : "assistant-avatar"}">${isUser ? "W" : icon("spark", 15)}</div><div class="message-body"><div class="message-meta"><strong>${isUser ? "你" : "CordiAct"}</strong><time>${message.time}</time></div><div class="message-text">${escapeHtml(message.text).replace(/`([^`]+)`/g, "<code>$1</code>")}</div>${!isUser ? '<div class="message-tools"><button data-copy>复制</button><button>继续</button></div>' : ""}</div></article>`;
}

function renderComposer() {
  return `<div class="composer-wrap"><div class="composer"><textarea id="composer-input" rows="1" placeholder="输入任务，或输入 /help 查看命令…">${escapeHtml(state.composer)}</textarea><div class="composer-footer"><div class="composer-options"><button class="mode-pill">${icon("spark", 15)}计划${icon("chevron-down", 13)}</button><button class="composer-option">${icon("shield", 15)}自动审批</button><button class="composer-option">${icon("code", 15)}main</button></div><div class="composer-hint">⌘ ↵ 发送</div><button class="send-button" data-send aria-label="发送" ${state.composer.trim() ? "" : "disabled"}>${icon("arrow-up", 18)}</button></div></div><p class="composer-footnote">CordiAct 会在执行前展示需要确认的操作</p></div>`;
}

function renderChat() {
  const hasMessages = state.messages.length > 0;
  return `<section class="chat-view"><div class="chat-scroll">${hasMessages ? `<div class="thread-head"><span class="thread-status"><i></i> 活跃会话</span><button class="thread-menu">${icon("grid", 15)} 视图</button></div><div class="messages">${state.messages.map(renderMessage).join("")}</div>` : renderWelcome()}</div>${renderComposer()}</section>`;
}

function renderPluginCard(plugin: PluginCard) {
  return `<article class="plugin-card"><div class="plugin-card-top"><div class="plugin-icon ${plugin.accent}">${icon(plugin.id === "test-first" ? "check" : plugin.id === "release-notes" ? "book" : "spark", 20)}</div><div class="plugin-title"><div><h3>${plugin.name}</h3>${plugin.verified ? '<span class="verified">' + icon("check", 12) + "已验证</span>" : '<span class="community">社区</span>'}</div><p>${plugin.description}</p></div><label class="switch"><input type="checkbox" data-plugin="${plugin.id}" ${plugin.enabled ? "checked" : ""} /><span></span></label></div><div class="plugin-meta"><span>${icon("plug", 14)} ${plugin.tools} 个工具</span><span>${icon("lock", 14)} ${plugin.scope}</span><span>${plugin.source}</span><b>v${plugin.version}</b></div></article>`;
}

function renderPlugins() {
  const enabled = state.plugins.filter((plugin) => plugin.enabled).length;
  return `<section class="page-view plugin-view"><div class="page-heading"><div><p class="eyebrow">EXTENSIONS</p><h1>插件管理</h1><p>把常用能力接入工作台。插件运行在本机，启用前请确认来源和权限。</p></div><button class="button primary" data-add-plugin>${icon("plus", 16)} 导入插件</button></div><div class="plugin-toolbar"><div class="plugin-tabs"><button class="is-active">已安装 <b>${enabled}</b></button><button>市场 <b>12</b></button></div><label class="search-field">${icon("search", 17)}<input placeholder="搜索插件" /></label><button class="button ghost" data-refresh>${icon("refresh", 16)} 重新加载</button></div><div class="notice"><span>${icon("shield", 18)}</span><div><strong>插件是受信任的本地代码</strong><p>它们可以看到当前会话和工作区数据。CordiAct 会保留每个插件的来源、权限和启停状态。</p></div><button aria-label="关闭提示" data-dismiss-notice>${icon("x", 16)}</button></div><div class="plugin-grid">${state.plugins.map(renderPluginCard).join("")}</div><div class="marketplace-row"><div class="marketplace-mark">${icon("blocks", 20)}</div><div><strong>添加一个插件市场</strong><p>连接团队维护的 Git 或 npm 市场，保持插件来源可审计。</p></div><button class="button ghost">添加来源</button></div></section>`;
}

function renderHistory() {
  return `<section class="page-view history-view"><div class="page-heading"><div><p class="eyebrow">SESSIONS</p><h1>任务记录</h1><p>所有会话和回合都保留在本地，可从终端和工作台继续。</p></div><button class="button primary" data-new-session>${icon("plus", 16)} 新建会话</button></div><div class="history-list">${sessions.map((session) => `<button class="history-row" data-session="${session.id}"><span class="history-mark">${icon("message", 17)}</span><span><strong>${session.title}</strong><small>${session.branch} · ${session.time}</small></span><span class="history-arrow">${icon("chevron-right", 17)}</span></button>`).join("")}</div></section>`;
}

function renderHelp() {
  return `<section class="page-view help-view"><div class="page-heading"><div><p class="eyebrow">COMMANDS</p><h1>帮助与命令</h1><p>常用操作随手可达，终端命令和工作台共享同一套会话。</p></div></div><div class="help-grid"><article><span class="help-icon">${icon("terminal")}</span><h3>终端命令</h3><p><code>/new</code> 新会话　<code>/clear</code> 清空上下文　<code>/diff</code> 查看改动</p></article><article><span class="help-icon blue">${icon("shield")}</span><h3>审批与沙盒</h3><p>每一次需要权限的操作都会先展示命令、范围和生效时长。</p></article><article><span class="help-icon amber">${icon("plug")}</span><h3>插件</h3><p>通过 <code>--plugin</code> 加载经过审查的绝对路径模块。</p></article></div></section>`;
}

function renderMain() {
  const content =
    state.view === "chat"
      ? renderChat()
      : state.view === "plugins"
        ? renderPlugins()
        : state.view === "history"
          ? renderHistory()
          : renderHelp();
  return `${renderSidebar()}<div class="shell"><div class="topbar-wrap">${renderTopbar()}</div><main>${content}</main></div>`;
}

function render() {
  const root = document.querySelector<HTMLDivElement>("#app");
  if (!root) throw Error("missing app root");
  root.innerHTML = renderMain();
  bindEvents(root);
  connectBridge();
}

function connectBridge() {
  const bridge = window.cordiact;
  if (bridgeConnected || !bridge) return;
  bridgeConnected = true;
  const loadPlugins = async () => {
    const value = bridge.request
      ? await bridge
          .request("plugin/list", { cwds: [], marketplaceKinds: ["local"] })
          .catch(() => undefined)
      : undefined;
    if (!value || typeof value !== "object") return;
    const marketplaces = (value as { marketplaces?: unknown }).marketplaces;
    if (!Array.isArray(marketplaces)) return;
    const rows = marketplaces.flatMap((marketplace) => {
      if (!marketplace || typeof marketplace !== "object") return [];
      const items = (marketplace as { plugins?: unknown }).plugins;
      if (!Array.isArray(items)) return [];
      return items.flatMap((item) => {
        if (!item || typeof item !== "object") return [];
        const plugin = item as Record<string, unknown>;
        const id = typeof plugin.id === "string" ? plugin.id : undefined;
        const name = typeof plugin.name === "string" ? plugin.name : id;
        if (!id || !name) return [];
        const info = plugin.interface;
        const description =
          info &&
          typeof info === "object" &&
          typeof (info as { shortDescription?: unknown }).shortDescription ===
            "string"
            ? (info as { shortDescription: string }).shortDescription
            : "本地插件能力";
        return [
          {
            id,
            name,
            description,
            source: typeof plugin.source === "object" ? "本地市场" : "CordiAct",
            version:
              typeof plugin.localVersion === "string"
                ? plugin.localVersion
                : "local",
            scope: "按插件声明",
            tools: 0,
            enabled: plugin.enabled === true,
            verified: plugin.installPolicy === "INSTALLED_BY_DEFAULT",
            accent: "blue" as const,
          },
        ];
      });
    });
    if (rows.length) {
      state.plugins = rows;
      render();
    }
  };
  void loadPlugins();
  if (!bridge.subscribe) return;
  bridge.subscribe((event) => {
    const { method, params } = event;
    if (method === "item/agentMessageDelta") {
      const delta = typeof params.delta === "string" ? params.delta : "";
      const last = state.messages.at(-1);
      if (last?.role === "assistant" && last.kind !== "approval")
        last.text += delta;
      else if (delta)
        state.messages.push({
          role: "assistant",
          text: delta,
          time: currentTime(),
        });
      render();
    } else if (method === "approval/requested") {
      state.messages.push({
        role: "assistant",
        kind: "approval",
        text:
          typeof params.reason === "string"
            ? params.reason
            : "需要你的确认后继续",
        time: currentTime(),
      });
      render();
    } else if (method === "turn/completed") {
      render();
    } else if (method === "plugin/updated" && typeof params.id === "string") {
      const plugin = state.plugins.find((item) => item.id === params.id);
      if (plugin && typeof params.enabled === "boolean")
        plugin.enabled = params.enabled;
      render();
    } else if (method === "plugin/transaction/completed") {
      void loadPlugins();
    }
  });
}

function currentTime() {
  return new Intl.DateTimeFormat("zh-CN", {
    hour: "2-digit",
    minute: "2-digit",
  }).format(new Date());
}

async function sendMessage(value: string) {
  const text = value.trim();
  if (!text) return;
  state.messages.push({ role: "user", text, time: currentTime() });
  state.composer = "";
  render();
  const bridgeResult = await window.cordiact
    ?.request?.("turn/start", {
      threadId: state.selectedSession,
      input: [{ type: "text", text }],
    })
    .catch(() => undefined);
  if (bridgeResult) return;
  window.setTimeout(() => {
    state.messages.push({
      role: "assistant",
      text: "收到。我会先读取相关上下文，再给出下一步建议。你可以随时中断或调整计划。",
      time: currentTime(),
    });
    render();
  }, 420);
}

function bindEvents(root: HTMLElement) {
  root.querySelectorAll<HTMLElement>("[data-view]").forEach((element) => {
    element.addEventListener("click", () => {
      state.view = element.dataset.view as View;
      render();
    });
  });
  root.querySelectorAll<HTMLElement>("[data-session]").forEach((element) => {
    element.addEventListener("click", () => {
      state.selectedSession = element.dataset.session ?? "main";
      state.view = "chat";
      render();
    });
  });
  root
    .querySelectorAll<HTMLButtonElement>("[data-new-session]")
    .forEach((element) =>
      element.addEventListener("click", () => {
        state.selectedSession = "main";
        state.messages = [];
        state.view = "chat";
        render();
      }),
    );
  root.querySelectorAll<HTMLButtonElement>("[data-prompt]").forEach((element) =>
    element.addEventListener("click", () => {
      state.composer = element.dataset.prompt ?? "";
      render();
      document.querySelector<HTMLTextAreaElement>("#composer-input")?.focus();
    }),
  );
  const composer = root.querySelector<HTMLTextAreaElement>("#composer-input");
  composer?.addEventListener("input", () => {
    state.composer = composer.value;
    const button = root.querySelector<HTMLButtonElement>("[data-send]");
    if (button) button.disabled = !state.composer.trim();
  });
  composer?.addEventListener("keydown", (event) => {
    if ((event.metaKey || event.ctrlKey) && event.key === "Enter") {
      event.preventDefault();
      void sendMessage(state.composer);
    }
  });
  root
    .querySelector<HTMLButtonElement>("[data-send]")
    ?.addEventListener("click", () => void sendMessage(state.composer));
  root.querySelectorAll<HTMLButtonElement>("[data-approve]").forEach((button) =>
    button.addEventListener("click", () => {
      button.closest(".approval-card")?.classList.add("is-approved");
      button.textContent = "已允许";
      button.disabled = true;
    }),
  );
  root.querySelectorAll<HTMLButtonElement>("[data-deny]").forEach((button) =>
    button.addEventListener("click", () => {
      button.closest(".approval-card")?.classList.add("is-denied");
      button.textContent = "已拒绝";
      button.disabled = true;
    }),
  );
  root.querySelectorAll<HTMLInputElement>("[data-plugin]").forEach((input) =>
    input.addEventListener("change", () => {
      const plugin = state.plugins.find(
        (item) => item.id === input.dataset.plugin,
      );
      if (plugin) plugin.enabled = input.checked;
      void window.cordiact?.request?.("plugin/setEnabled", {
        id: input.dataset.plugin,
        enabled: input.checked,
      });
    }),
  );
  root
    .querySelector<HTMLButtonElement>("[data-refresh]")
    ?.addEventListener("click", (event) => {
      const button = event.currentTarget as HTMLButtonElement;
      button.classList.add("is-spinning");
      window.setTimeout(() => button.classList.remove("is-spinning"), 650);
    });
  root
    .querySelector<HTMLButtonElement>("[data-dismiss-notice]")
    ?.addEventListener("click", (event) => {
      (event.currentTarget as HTMLButtonElement).closest(".notice")?.remove();
    });
  root.querySelectorAll<HTMLButtonElement>("[data-copy]").forEach((button) =>
    button.addEventListener("click", () => {
      const text =
        button.closest(".message-body")?.querySelector(".message-text")
          ?.textContent ?? "";
      void navigator.clipboard?.writeText(text);
      button.textContent = "已复制";
      window.setTimeout(() => (button.textContent = "复制"), 1000);
    }),
  );
}

render();
