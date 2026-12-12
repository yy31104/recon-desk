import { Component, ElementRef, afterNextRender, computed, inject, Injector, signal, viewChild } from '@angular/core';
import { DatePipe } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { bootstrapApplication } from '@angular/platform-browser';
import { CaseSummary, Decision, Detail, Observation, Operator, Queue, ReviewEvent, RequestFailure, post, read } from './api';

type Anchor = Pick<Observation, 'reportId' | 'ordinal'>;
interface Draft { reason: string; decision: Decision | null }
interface Pages { cases: string[]; pending: string[] }

// List positions change when new reports arrive. Keep drafts tied to the exact observation.
function rowKey(caseId: string, row: Anchor): string {
  return `${caseId}:${row.reportId}:${row.ordinal}`;
}

@Component({
  selector: 'recon-app',
  imports: [DatePipe, FormsModule],
  templateUrl: './app.html'
})
class App {
  private readonly injector = inject(Injector);
  private readonly notice = viewChild<ElementRef<HTMLElement>>('notice');
  readonly user = signal<Operator | null>(null);
  readonly busy = signal(false);
  readonly initializing = signal(true);
  readonly message = signal('');
  readonly conflict = signal(false);
  readonly offline = signal(false);
  readonly queue = signal<Queue>({ cases: [], pending: [] });
  readonly pages = signal<Pages>({ cases: [], pending: [] });
  readonly detail = signal<Detail | null>(null);
  readonly events = signal<ReviewEvent[]>([]);
  readonly current = computed(() => this.detail()?.investigation);
  readonly offPage = computed(() => !!this.current() && !this.queue().cases.some(c => c.id === this.current()?.id));
  readonly evidenceIndex = signal(0);
  readonly evidencePages = signal<string[]>([]);
  readonly evidenceChanged = signal(false);
  readonly choices = computed(() => {
    const detail = this.detail();
    if (!detail) return [];
    return detail.focused ? [...detail.observations, detail.focused] : detail.observations;
  });
  readonly evidence = computed(() => this.choices()[this.evidenceIndex()]);
  readonly laterEvidence = computed(() => {
    const last = this.events().at(-1);
    return last?.version === 2 && last.evidenceRevision != null
      ? (this.detail()?.evidenceRevision ?? 0) - last.evidenceRevision : 0;
  });
  private readonly evidenceTitle = viewChild<ElementRef<HTMLElement>>('evidenceTitle');
  readonly reviewer = computed(() => this.user()?.role === 'REVIEWER');
  readonly canDecide = computed(() => this.current()?.state === 'CLAIMED'
    && this.current()?.owner === this.user()?.username && this.reviewer());
  private readonly selections = new Map<string, Anchor>();
  private readonly revisions = new Map<string, number>();
  private readonly changed = new Set<string>();
  private readonly drafts = new Map<string, Draft>();
  draft: Draft = { reason: '', decision: null };
  username = '';
  password = '';

  constructor() {
    void this.session();
  }

  private clearSession() {
    this.user.set(null);
    this.detail.set(null);
    this.queue.set({ cases: [], pending: [] });
    this.pages.set({ cases: [], pending: [] });
    this.events.set([]);
    this.selections.clear();
    this.conflict.set(false);
    this.evidencePages.set([]);
    this.evidenceChanged.set(false);
    this.changed.clear();
    this.revisions.clear();
    this.drafts.clear();
    this.draft = { reason: '', decision: null };
    this.password = '';
  }

  private async run(task: () => Promise<void>, login = false) {
    if (this.busy()) return;
    this.busy.set(true);
    this.message.set('');
    this.offline.set(false);
    try {
      await task();
    } catch (error) {
      const status = error instanceof RequestFailure ? error.status : 0;
      if (status === 409) {
        this.conflict.set(true);
        this.message.set('This case changed. Refresh and check ownership and evidence before continuing. Your draft is still here.');
      } else if (status === 401) {
        this.clearSession();
        if (!this.initializing()) {
          this.message.set(login ? 'Check your username and password.' : 'Your session expired. Sign in again.');
        }
      } else if (status === 403) {
        this.message.set('Access denied. Check your account or sign in again.');
      } else if (status === 400) {
        this.message.set('Check your decision, reason and evidence before submitting.');
      } else {
        this.offline.set(true);
        const incident = error instanceof RequestFailure && error.incident ? ' Reference ' + error.incident : '';
        this.message.set(status ? 'The server could not complete this request. Refresh to check the saved state.' + incident
          : 'Connection lost. Reconnect and refresh to check the saved state.');
      }
      if (this.message()) {
        afterNextRender(() => this.notice()?.nativeElement.focus(), { injector: this.injector });
      }
    } finally {
      this.busy.set(false);
      this.initializing.set(false);
    }
  }

  session() {
    return this.run(async () => {
      this.user.set(await read<Operator>('/me'));
      await this.load();
    });
  }

  signIn() {
    return this.run(async () => {
      const credentials = new URLSearchParams({ username: this.username.trim(), password: this.password });
      this.password = '';
      await post('/login', credentials);
      this.user.set(await read<Operator>('/me'));
      await this.load();
    }, true);
  }

  signOut() {
    return this.run(async () => {
      await post('/logout');
      this.clearSession();
      this.username = '';
      this.conflict.set(false);
    });
  }

  refresh(id = this.current()?.id) {
    return this.run(() => this.load(id));
  }

  selectEvidence(index: number) {
    const detail = this.detail();
    const row = this.choices()[index];
    if (!detail || !row) return;
    const id = detail.investigation.id;
    const key = rowKey(id, row);
    this.selections.set(id, { reportId: row.reportId, ordinal: row.ordinal });
    this.evidenceIndex.set(index);
    this.draft = this.drafts.get(key) ?? { reason: '', decision: null };
    this.drafts.set(key, this.draft);
  }

  move(list: keyof Pages, forward: boolean) {
    const stack = this.pages()[list];
    const next = list === 'cases' ? this.queue().nextCaseCursor : this.queue().nextPendingCursor;
    if (forward ? !next : !stack.length) return;
    const pages = { ...this.pages(), [list]: forward ? [...stack, next!] : stack.slice(0, -1) };
    return this.run(() => this.load(list === 'cases' ? undefined : this.current()?.id, pages));
  }

  newest() {
    return this.run(() => this.load(undefined, { cases: [], pending: [] }));
  }

  pageEvidence(forward: boolean) {
    const stack = this.evidencePages();
    const next = this.detail()?.nextCursor;
    if (forward ? !next : !stack.length) return;
    return this.showEvidence(undefined, forward ? [...stack, next!] : stack.slice(0, -1));
  }

  showEvidence(anchor?: Anchor, cursors: string[] = []) {
    const id = this.current()?.id;
    if (!id) return;
    return this.run(async () => {
      await this.load(id, this.pages(), { cursors, anchor });
      afterNextRender(() => this.evidenceTitle()?.nativeElement.focus(), { injector: this.injector });
    });
  }

  private async load(id?: string, pages = this.pages(), jump?: { cursors: string[]; anchor?: Anchor }) {
    const query = new URLSearchParams();
    if (pages.cases.length) query.set('caseCursor', pages.cases.at(-1)!);
    if (pages.pending.length) query.set('pendingCursor', pages.pending.at(-1)!);
    const queue = await read<Queue>(query.size ? '/cases?' + query : '/cases');
    // New imports can push the active row past a page boundary. Keep its exact ID on refresh.
    const selected = id ?? queue.cases[0]?.id;
    if (!selected) {
      this.detail.set(null);
      this.events.set([]);
    } else {
      const path = '/cases/' + selected;
      const events = await read<ReviewEvent[]>(path + '/history');
      const anchor = jump ? jump.anchor : (this.selections.get(selected) ?? events.at(-1));
      const cursors = jump?.cursors ?? [];
      const params = new URLSearchParams();
      if (cursors.length) params.set('cursor', cursors.at(-1)!);
      if (anchor) {
        params.set('focusReportId', anchor.reportId);
        params.set('focusOrdinal', String(anchor.ordinal));
      }
      const detail = await read<Detail>(params.size ? path + '?' + params : path);
      if (events.length !== detail.investigation.version) throw new RequestFailure(409);
      const index = !anchor ? 0 : detail.focused ? detail.observations.length
        : detail.observations.findIndex(row => rowKey(selected, row) === rowKey(selected, anchor));
      if (index < 0) throw new RequestFailure(409);

      // A transport failure can hide a committed decision. Reconcile only an
      // exact match against the owner's immutable event, without resubmitting.
      const last = events.at(-1);
      if (last?.version === 2 && last.actor === this.user()?.username) {
        const key = rowKey(selected, last);
        const draft = this.drafts.get(key);
        if (draft && draft.reason.trim() === last.reason && draft.decision === last.state) this.drafts.delete(key);
      }
      const prior = this.revisions.get(selected);
      if (prior !== undefined && prior !== detail.evidenceRevision) {
        // Keep the text, but require a new explicit choice for EVERY draft on this case.
        for (const [key, draft] of this.drafts) {
          if (key.startsWith(selected + ':')) draft.decision = null;
        }
        this.changed.add(selected);
      }
      this.revisions.set(selected, detail.evidenceRevision);
      this.evidenceChanged.set(this.changed.has(selected));
      this.evidencePages.set(cursors);
      this.detail.set(detail);
      this.selectEvidence(index);
      this.events.set(events);
      queue.cases = queue.cases.map(item => item.id === selected ? detail.investigation : item);
    }
    // Commit both cursor stacks only after all reads succeeded.
    this.pages.set(pages);
    this.queue.set(queue);
    this.conflict.set(false);
  }

  submit(action: 'claim' | 'decisions') {
    const item = this.current();
    const evidence = this.evidence();
    if (!item || !evidence || this.conflict() || this.offline() || !this.reviewer()) return;
    if (action === 'decisions' && (!this.canDecide() || !this.draft.decision || !this.draft.reason.trim())) return;
    const body = { version: item.version, reportId: evidence.reportId, ordinal: evidence.ordinal,
      ...(action === 'decisions' ? { ...this.draft, evidenceRevision: this.detail()!.evidenceRevision } : {}) };
    return this.run(async () => {
      await post('/cases/' + item.id + '/' + action, body);
      if (action === 'decisions') this.drafts.delete(rowKey(item.id, evidence));
      await this.load(item.id);
    });
  }

  title(item: CaseSummary): string {
    if (item.category === 'MISSING_INTERNAL' && item.field === 'journal_count') return 'Missing internal entry';
    if (item.category === 'TIMING_ONLY') return 'Settlement timing difference';
    return this.words(item.category);
  }

  words(value: string) {
    return value.charAt(0).toUpperCase() + value.slice(1).toLowerCase().replaceAll('_', ' ');
  }

  display(value: unknown) {
    return value === null ? 'null' : typeof value === 'string' ? value : JSON.stringify(value);
  }

  initials(username: string) {
    return username.split('-').at(-1)!.slice(0, 1).toUpperCase();
  }
}

bootstrapApplication(App).catch(error => console.error(error));
