// Load explicitly with --plugin /absolute/path/length.ts. No runtime SDK import.
import type { Plugin } from "../../packages/sdk/src/index.ts";
export default {
  id: "length-example",
  activate(api) {
    api.tool({
      name: "fixture_length",
      description: "Count Unicode code points in the supplied text.",
      readOnly: true,
      parameters: {
        type: "object",
        properties: { text: { type: "string" } },
        required: ["text"],
        additionalProperties: false,
      },
      run({ text }) {
        if (typeof text !== "string") throw Error("missing text");
        return { length: [...text].length };
      },
    });
  },
} satisfies Plugin;
