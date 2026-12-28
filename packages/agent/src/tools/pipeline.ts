import type { ToolMiddleware as SdkToolMiddleware } from "@cordiact/sdk";
import type { Turn } from "../turn.ts";
import type { Outcome, Invocation } from "./router.ts";

/** The stable identity and input passed through the tool execution seam. */
export interface ToolCall {
  readonly name: string;
  readonly input: unknown;
  readonly callId: string;
  readonly nested: boolean;
}

/** Context available to every tool middleware in a turn. */
export interface ToolCallContext {
  readonly turn: Turn;
  readonly call: ToolCall;
  readonly invocation: Invocation;
  readonly threadId: string;
  readonly cwd: string;
  readonly sandbox: Turn["settings"]["sandbox"];
  readonly signal: AbortSignal;
}

export type ToolCallResult = Outcome;
export type ToolNext = () => Promise<ToolCallResult>;
export type ToolPipelineMiddleware = (
  context: ToolCallContext,
  next: ToolNext,
) => Promise<ToolCallResult> | ToolCallResult;

/**
 * Composes tool middleware around the existing Definition.run boundary.
 * Registration order is outer-to-inner and disposal restores the prior chain.
 */
export class ToolPipeline {
  readonly #middleware: ToolPipelineMiddleware[] = [];

  use(middleware: ToolPipelineMiddleware): () => void {
    if (typeof middleware !== "function")
      throw Error("invalid tool middleware");
    this.#middleware.push(middleware);
    let active = true;
    return () => {
      if (!active) return;
      active = false;
      const index = this.#middleware.indexOf(middleware);
      if (index >= 0) this.#middleware.splice(index, 1);
    };
  }

  async execute(
    context: ToolCallContext,
    terminal: ToolNext,
  ): Promise<ToolCallResult> {
    const chain = [...this.#middleware];
    const dispatch = async (index: number): Promise<ToolCallResult> => {
      const middleware = chain[index];
      if (!middleware) return terminal();
      return middleware(context, () => dispatch(index + 1));
    };
    return dispatch(0);
  }

  clear() {
    this.#middleware.length = 0;
  }

  /** Adapter used by the public SDK activation surface. */
  useExternal(middleware: SdkToolMiddleware): () => void {
    return this.use(async (context, next) =>
      (
        middleware as unknown as (
          context: ToolCallContext,
          next: ToolNext,
        ) => ToolCallResult | Promise<ToolCallResult>
      )(context, next),
    );
  }
}
