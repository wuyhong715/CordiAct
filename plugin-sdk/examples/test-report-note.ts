import type { StatefulTextTool } from '@cordiact/plugin-sdk';

const recordNote: StatefulTextTool = (text, state) => {
  const count = Math.min(999, (Number(state) || 0) + 1);
  return { text: `Note ${count}: ${text.slice(0, 200)}`, state: String(count) };
};

export default recordNote;
