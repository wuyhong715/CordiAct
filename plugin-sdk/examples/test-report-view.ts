import type { VerificationView } from '@cordiact/plugin-sdk';

const reportView: VerificationView = ({ report, state, action }) => {
  const showAll = action === 'toggle-cases' ? state !== 'all' : state === 'all';
  const cases = report.cases.filter(test => showAll || !test.passed);
  const lines = cases.map(test => `${test.passed ? 'Pass' : 'Fail'} · ${test.name}`.replace(/[\x00-\x1f\x7f-\x9f]/g, ' '));
  const actions = [{ id: 'toggle-cases', label: showAll ? 'Show failures' : 'Show all cases' }];
  if (report.status !== 'PASSED') actions.push({ id: 'view-source', label: 'Open test source' });
  return {
    state: showAll ? 'all' : '',
    lines: lines.length ? lines : ['No matching cases'],
    actions,
    ...(action === 'view-source' && report.status !== 'PASSED' ? { openSource: true as const } : {}),
  };
};

export default reportView;
