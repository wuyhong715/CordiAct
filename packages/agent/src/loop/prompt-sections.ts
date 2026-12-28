import type { Content, InputItem } from "../types.ts";

export type PromptRole = "developer" | "user";
export interface PromptSection {
  readonly id: string;
  readonly role: PromptRole;
  /** Sections with the same merge key become one message when adjacent. */
  readonly mergeKey: string;
  readonly order: number;
  readonly content: readonly Content[];
}
export type PromptMessage = (
  role: PromptRole,
  ...content: Content[]
) => InputItem;

/**
 * Composes prompt sections deterministically while preserving the legacy
 * message grouping used by `initialContext`.
 */
export class PromptSectionAssembler {
  readonly #message: PromptMessage;
  readonly #sections = new Map<string, PromptSection>();

  constructor(message: PromptMessage) {
    this.#message = message;
  }

  add(section: PromptSection): this {
    if (!/^[a-z][a-z0-9_.-]{0,63}$/.test(section.id))
      throw Error("invalid prompt section id");
    if (this.#sections.has(section.id))
      throw Error("duplicate prompt section " + section.id);
    if (!Number.isFinite(section.order))
      throw Error("invalid prompt section order");
    this.#sections.set(section.id, {
      ...section,
      content: [...section.content],
    });
    return this;
  }

  remove(id: string): boolean {
    return this.#sections.delete(id);
  }

  ids(): string[] {
    return [...this.#sections.values()]
      .sort((a, b) => a.order - b.order)
      .map((section) => section.id);
  }

  assemble(): InputItem[] {
    const out: InputItem[] = [];
    let previous: PromptSection | undefined;
    for (const section of [...this.#sections.values()].sort(
      (a, b) => a.order - b.order,
    )) {
      if (
        previous &&
        previous.role === section.role &&
        previous.mergeKey === section.mergeKey &&
        out.at(-1)
      ) {
        out[out.length - 1] = this.#message(
          section.role,
          ...(out.at(-1)!.content as Content[]),
          ...section.content,
        );
      } else {
        out.push(this.#message(section.role, ...section.content));
      }
      previous = section;
    }
    return out;
  }
}
