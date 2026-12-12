export interface Operator {
  username: string;
  role: 'REVIEWER' | 'VIEWER';
  workspace: string;
}

export type Decision = 'RESOLVED' | 'ESCALATED';
export type State = 'OPEN' | 'CLAIMED' | Decision;

export interface CaseSummary {
  id: string;
  provider: string;
  category: string;
  scope: 'INVENTORY' | 'SETTLEMENT_WINDOW';
  field: string;
  objectId: string;
  windowDate: string | null;
  createdAt: string;
  owner: string | null;
  version: number;
  state: State;
}

export interface Queue {
  cases: CaseSummary[];
  pending: { reportId: string; businessDate: string; providerKey: string }[];
  nextCaseCursor?: string;
  nextPendingCursor?: string;
}

export interface Observation {
  reportId: string;
  ordinal: number;
  sourceIndex: number | null;
  digest: string;
  matcherRevision: string;
  businessDate: string;
  statementVersion: number;
  importedAt: string;
  actual: unknown;
  expected: unknown;
  refs: string[];
}

export interface Detail {
  investigation: CaseSummary;
  observations: Observation[];
  evidenceRevision: number;
  nextCursor?: string;
  focused?: Observation;
}

export interface ReviewEvent {
  version: number;
  actor: string;
  reason: string | null;
  state: State;
  reportId: string;
  ordinal: number;
  occurredAt: string;
  evidenceRevision: number | null;
}

export class RequestFailure extends Error {
  constructor(readonly status: number, readonly incident?: string | null) {
    super('HTTP ' + status);
  }
}

export async function read<T>(url: string): Promise<T> {
  const response = await fetch(url, { signal: AbortSignal.timeout(15000) });
  if (!response.ok) throw new RequestFailure(response.status, response.headers.get('X-Incident-Id'));
  return response.json();
}

// A new session after sign-in has its own token. Credentials never enter browser storage.
export async function post(url: string, data?: object): Promise<void> {
  const { token, headerName } = await read<{ token: string; headerName: string }>('/csrf');
  const body = data instanceof URLSearchParams ? data : JSON.stringify(data);
  const headers = new Headers({ [headerName]: token });
  if (typeof body === 'string') headers.set('Content-Type', 'application/json');
  const response = await fetch(url, { method: 'POST', headers, body, signal: AbortSignal.timeout(15000) });
  if (!response.ok) throw new RequestFailure(response.status, response.headers.get('X-Incident-Id'));
}
