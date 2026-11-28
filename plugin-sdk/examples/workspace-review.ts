import type { ConfiguredTextTool } from '../index.js';

const summarize: ConfiguredTextTool = (text, settings) => {
  const trimmed = text.trim();
  const summary = settings['letter-case'] === 'uppercase' ? trimmed.toUpperCase() : trimmed;
  return settings['add-label'] === true ? `审阅：${summary}` : summary;
};

export default summarize;
