// OpenAI Codex rust-v0.180.0 app-server/src/request_processors/
// account_processor.rs (Apache-2.0). The login crate owns credentials and
// callback validation. This layer only handles the v2 client lifecycle.
import { randomUUID } from "node:crypto";
import type { AccountLoginCompletedNotification } from "@codex-v2/AccountLoginCompletedNotification";
import type { AccountUpdatedNotification } from "@codex-v2/AccountUpdatedNotification";
import type { GetAccountResponse } from "@codex-v2/GetAccountResponse";
import type { LoginAccountResponse } from "@codex-v2/LoginAccountResponse";
import { string, accountLimits, type System, type Dict } from "@cordiact/agent";
import { answer, RpcError, type Connection } from "./connection.ts";

type Identity = Pick<GetAccountResponse, "account" | "userId">;
type Challenge =
  | { type: "browser"; url: string }
  | { type: "device"; url: string; code: string };
type ActiveLogin = {
  id: string;
  cancel: AbortController;
  done: Promise<void>;
};
const timeLimit = 10 * 60 * 1000;

function flag(value: unknown) {
  if (value == null) return false;
  if (typeof value !== "boolean") throw Error("expected a boolean");
  return value;
}

export class Accounts {
  #active?: ActiveLogin;
  readonly #system: System;
  readonly #rpc: Connection;
  readonly #openai: boolean;
  readonly #invalidate: () => Promise<void>;

  constructor(
    system: System,
    rpc: Connection,
    openai: boolean,
    invalidate: () => Promise<void>,
  ) {
    this.#system = system;
    this.#rpc = rpc;
    this.#openai = openai;
    this.#invalidate = invalidate;
  }

  get pending() {
    return !!this.#active;
  }

  #identity(refresh: boolean) {
    return this.#system.call<Identity>("auth/account", { refresh });
  }

  async read(p: Dict) {
    const refresh = flag(p.refreshToken);
    const identity = this.#openai
      ? await this.#identity(refresh)
      : { account: null, userId: null };
    const result: GetAccountResponse = {
      ...identity,
      requiresOpenaiAuth: this.#openai,
    };
    return answer({ ...result, workspaceRouting: null });
  }

  limits(p: Dict, system: System, provider: string) {
    flag(p.excludeResetCreditDetails);
    flag(p.supportsLunaReserve);
    // Return the promise to the RPC dispatcher so a slow meter cannot block
    // command termination, turn interrupts, or an account change.
    return answer(
      accountLimits(system).then((result) => {
        switch (result.status) {
          case "ok":
            return result.response;
          case "apiKey":
            throw new RpcError(
              -32600,
              "chatgpt authentication required to read rate limits",
            );
          case "noAccount":
            throw new RpcError(
              -32600,
              "codex account authentication required to read rate limits",
            );
          case "unavailable":
            throw new RpcError(
              -32600,
              "usage is unavailable for model provider `" + provider + "`",
              { reason: "usageUnavailable" },
            );
        }
      }),
    );
  }

  async #updated() {
    const { account } = await this.#identity(false);
    return {
      authMode:
        account?.type === "chatgpt"
          ? "chatgpt"
          : account?.type === "apiKey"
            ? "apikey"
            : null,
      planType: account?.type === "chatgpt" ? account.planType : null,
      reason: null,
    } satisfies AccountUpdatedNotification;
  }

  #complete(
    loginId: string | null,
    error: string | null,
    onboardingEntrypoint: "life_sciences" | null = null,
  ) {
    this.#rpc.notify("account/login/completed", {
      loginId,
      error,
      success: !error,
      onboardingEntrypoint,
    } satisfies AccountLoginCompletedNotification);
  }

  async close() {
    const active = this.#active;
    if (!active) return;
    active.cancel.abort();
    await active.done;
  }

  async cancel(p: Dict) {
    const id = string(p.loginId);
    if (!/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(id))
      throw Error("invalid login id");
    if (this.#active?.id !== id.toLowerCase())
      return answer({ status: "notFound" });
    await this.close();
    return answer({ status: "canceled" });
  }

  async logout() {
    await this.close();
    await this.#invalidate();
    await this.#system.call("logout");
    const payload = await this.#updated();
    return answer({}, () => this.#rpc.notify("account/updated", payload));
  }

  async start(p: Dict) {
    if (p.type === "apiKey") {
      const key = string(p.apiKey, "apiKey").trim();
      if (!key || /\s/.test(key) || key.length > 8192)
        throw Error("invalid API key");
      await this.close();
      await this.#invalidate();
      await this.#system.call("login", { mode: "api_key", key });
      const updated = await this.#updated();
      return answer({ type: "apiKey" } satisfies LoginAccountResponse, () => {
        this.#complete(null, null);
        this.#rpc.notify("account/updated", updated);
      });
    }
    if (p.type !== "chatgpt" && p.type !== "chatgptDeviceCode")
      throw Error("unsupported account login type");
    if (
      p.appBrand != null &&
      p.appBrand !== "codex" &&
      p.appBrand !== "chatgpt"
    )
      throw Error("unsupported app brand");
    const params = {
      mode: p.type === "chatgpt" ? "browser" : "device",
      editor: true,
      streamlined: flag(p.codexStreamlinedLogin),
      hosted: flag(p.useHostedLoginSuccessPage),
      brand: p.appBrand,
    };
    await this.close();
    await this.#invalidate();
    const id = randomUUID();
    const start = Promise.withResolvers<LoginAccountResponse>();
    const cancel = new AbortController();
    const timeout = AbortSignal.timeout(timeLimit);
    const signal = AbortSignal.any([timeout, cancel.signal]);
    let announced = false;
    const job = this.#system.call<
      { onboardingEntrypoint?: "life_sciences" } | null,
      Challenge
    >("login", params, signal, (event) => {
      announced = true;
      start.resolve(
        event.type === "device"
          ? {
              type: "chatgptDeviceCode",
              loginId: id,
              verificationUrl: event.url,
              userCode: event.code,
            }
          : { type: "chatgpt", loginId: id, authUrl: event.url },
      );
    });
    const done = job
      .then(async (result) => {
        const updated = await this.#updated();
        this.#complete(id, null, result?.onboardingEntrypoint);
        this.#rpc.notify("account/updated", updated);
      })
      .catch(() => {
        // The upstream failure can contain callback data. Never echo it.
        const error = timeout.aborted
          ? "Login timed out"
          : cancel.signal.aborted
            ? "Login was not completed"
            : "Account login failed";
        if (announced) this.#complete(id, error);
        else start.reject(Error(error));
      })
      .finally(() => {
        if (this.#active?.id === id) this.#active = undefined;
      });
    this.#active = { id, cancel, done };
    return answer(start.promise);
  }
}
