import http from 'k6/http';
import exec from 'k6/execution';
import { Counter } from 'k6/metrics';

const ids = __IDS__;
const vus = __VUS__;
const count = __COUNT__;
const rate = __RATE__;
const label = '__LABEL__';
const plan = __PLAN__;
const approved = new Counter('approved');
const rejected = new Counter('rejected');
const observed = new Counter('observed');
const connectionRefused = new Counter('connection_refused');
const observeConnectionRefusals = label === 'attendance-burst';

export const options = {
  scenarios: {
    batch: rate > 0
      ? { executor: 'constant-arrival-rate', rate, duration: (count / rate) + 's', preAllocatedVUs: vus }
      : { executor: 'per-vu-iterations', vus, iterations: count / vus, maxDuration: '2m' },
  },
  summaryTrendStats: ['avg', 'p(95)', 'p(99)'],
  thresholds: {
    approved: [observeConnectionRefusals ? 'count>0' : 'count==__SUCCESSES__'],
    observed: ['count==' + count],
    rejected: ['count==' + (count - __SUCCESSES__)],
    http_reqs: ['count==' + count],
  },
};

export default function () {
  const iteration = exec.scenario.iterationInTest;
  // The arrival-rate executor can start one extra iteration at the duration boundary.
  if (iteration >= count) {
    return;
  }
  const id = ids[ids.length === 1 ? 0 : iteration];
  const request = plan[iteration] ?? {
    path: '/api/approvals/' + id + '/approve', token: '__JWT__', successStatus: 204,
  };
  const res = http.post('http://host.docker.internal:__PORT__' + request.path, null, {
    headers: { Authorization: 'Bearer ' + request.token },
    redirects: 0,
    timeout: '20s',
    tags: { name: label },
  });
  const success = res.status === request.successStatus;
  const expectedRejection = ids.length === 1 && res.status === 409
    && /"(APPROVAL_NOT_IN_PROGRESS|APPROVAL_CANCEL_NOT_ALLOWED)"/.test(res.body ?? '');
  approved.add(Number(success));
  rejected.add(Number(expectedRejection));
  const refused = observeConnectionRefusals && res.status === 0 && res.error_code === 1212;
  connectionRefused.add(Number(refused));
  observed.add(Number(success || expectedRejection || refused));
  if (!success && !expectedRejection && !refused) {
    console.error('LOAD_HTTP_ERROR ' + JSON.stringify({ label, status: res.status, errorCode: res.error_code }));
  }
}

export function handleSummary(data) {
  const m = data.metrics;
  return { stdout: 'LOAD_RESULT ' + JSON.stringify({
    label, vus, docs: ids.length, approved: m.approved?.values.count ?? 0, rejected: m.rejected?.values.count ?? 0,
    connectionRefused: m.connection_refused?.values.count ?? 0,
    dropped: m.dropped_iterations?.values.count ?? 0, rps: m.http_reqs?.values.rate, ms: m.http_req_duration?.values,
  }) + '\n' };
}
