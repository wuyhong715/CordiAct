import type { ClientComponent } from '@cordiact/plugin-sdk';

const tips: ClientComponent = ({ state, action }) => {
  const expanded = action === 'toggle' ? state !== 'expanded' : state === 'expanded';
  return {
    state: expanded ? 'expanded' : '',
    lines: expanded ? ['Run the project test and open its report from the session toolbar.'] : ['Test review'],
    actions: [{ id: 'toggle', label: expanded ? 'Hide help' : 'Show help' }],
  };
};

export default tips;
