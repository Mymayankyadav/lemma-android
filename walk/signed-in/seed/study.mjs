// The made-up person's study: core's own example workspace (src/data/demo/fixture.json) as rows of the live tables, so the
// signed-in pictures and the example ones show the same subjects, projects, checkpoints, cards and sessions.
import {createHash} from 'node:crypto';

const DAY = 86_400_000;
/** One fixed id per name, so a second run makes the same rows. */
export function id(name) {
  const hex = createHash('sha256').update(`lemma-walk:${name}`).digest('hex');
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-4${hex.slice(13, 16)}-8${hex.slice(17, 20)}-${hex.slice(20, 32)}`;
}

/** The fixture's date marks (@now, @day, @date, @due), as core's hydrateFixture reads them, for a zone with a fixed offset. */
export function dates(now, offsetMinutes = 330, rollover = 4) {
  const shift = offsetMinutes * 60_000 - rollover * 3_600_000;
  const today = Math.floor((now + shift) / DAY);
  const start = day => day * DAY - shift;
  return value => {
    const [mark, a, b, c] = value.split(':');
    if (mark === '@now') return new Date(now + Number(a) * 60_000).toISOString();
    if (mark === '@due') return new Date(start(today + Number(a))).toISOString();
    if (mark === '@date') return new Date((today + Number(a)) * DAY).toISOString().slice(0, 10);
    if (mark === '@day') {
      const day = today + Number(a), span = day === today ? Math.max(0, now - start(day)) : DAY;
      return new Date(start(day) + Number(b) * span + Number(c ?? 0) * 60_000).toISOString();
    }
    return value;
  };
}

/** {table: rows} in an order the foreign keys allow. */
export function studyRows(fixture, user, now) {
  const at = dates(now);
  const read = value => typeof value === 'string' && value.startsWith('@') ? at(value)
    : Array.isArray(value) ? value.map(read)
    : value && typeof value === 'object' ? Object.fromEntries(Object.entries(value).map(([key, item]) => [key, read(item)])) : value;
  const f = read(fixture), owner = row => ({user_id: user, ...row});
  const project = slug => f.projects.find(row => row.slug === slug || row.id === slug);
  const checkpoint = (projectId, code) => code ? id(f.checkpoints.find(row => row.projectId === projectId && row.code === code).id) : null;
  const source = (projectId, short) => {
    const found = short && f.sources.find(row => row.projectId === projectId && row.short === short);
    return found ? id(found.id) : null;
  };
  const concepts = [...f.concepts], placed = new Set(), ordered = [];
  while (concepts.length) {
    const ready = concepts.filter(row => !row.parentId || placed.has(row.parentId) || !f.concepts.some(other => other.id === row.parentId));
    if (!ready.length) throw new Error('the example workspace has concepts in a circle');
    for (const row of ready) { ordered.push(row); placed.add(row.id); concepts.splice(concepts.indexOf(row), 1); }
  }
  const sessions = f.sessions.map(row => ({row, key: id(row.id)}));
  const cards = f.notes.flatMap(item => item.cards.map(card => ({card, note: id(item.note.noteId)})));
  const known = new Set(cards.map(({card}) => card.id));
  return {
    styles: f.styles.map(row => owner({key: row.key, name: row.name, icon: row.icon, instructions: row.instructions, position: row.position})),
    subjects: f.subjects.map(row => owner({id: id(row.id), name: row.name, glyph: row.glyph, hue: row.hue, position: row.position})),
    projects: f.projects.map(row => owner({id: id(row.id), slug: row.slug, subject_id: id(row.subjectId), title: row.title, goal: row.goal, style: row.style,
      status: row.status, created_at: row.createdAt, last_activity_at: row.lastActivityAt, target_date: row.targetDate ?? null, target_label: row.targetLabel ?? null,
      next_session_number: 1 + Math.max(0, ...f.sessions.filter(item => item.projectId === row.id).map(item => item.number))})),
    concepts: ordered.map(row => owner({id: id(row.id), subject_id: id(row.subjectId), slug: row.slug, name: row.name, blurb: row.blurb, level: row.level,
      parent_id: placed.has(row.parentId) ? id(row.parentId) : null, is_star: row.isStar ?? false})),
    concept_links: f.links.map(row => owner({from_id: id(row.fromId), to_id: id(row.toId), kind: row.kind})),
    sources: f.sources.map(row => owner({id: id(row.id), project_id: id(row.projectId), title: row.title, short: row.short, kind: row.kind ?? 'book', filename: row.filename,
      page_count: row.pageCount, status: row.status, has_text: row.hasText, outline: row.outline, created_at: row.createdAt, position: row.position ?? 0})),
    source_pages: f.sources.flatMap(row => (row.pages ?? []).map(page => owner({source_id: id(row.id), page: page.page, label: page.label, body: page.body}))),
    checkpoints: f.checkpoints.map(row => owner({id: id(row.id), project_id: id(row.projectId), code: row.code, position: row.position, title: row.title,
      objective: row.objective, criterion: row.criterion, steps: row.steps, pages: row.pages, source_id: source(row.projectId, row.sourceShort), status: row.status,
      current_step: row.currentStep, demonstrated_at: row.demonstratedAt, recheck_level: row.recheckLevel, recheck_due: row.recheckDue, recheck_prompt: row.recheckPrompt,
      needs_revisit: row.needsRevisit, stage: row.stage ?? null, due_on: row.dueOn ?? null})),
    checkpoint_prereqs: f.checkpoints.flatMap(row => (row.prereqs ?? []).map(code => owner({checkpoint_id: id(row.id), prereq_id: checkpoint(row.projectId, code)}))),
    checkpoint_concepts: f.checkpoints.flatMap(row => (row.conceptIds ?? []).filter(key => placed.has(key))
      .map(key => owner({checkpoint_id: id(row.id), concept_id: id(key)}))),
    sessions: sessions.map(({row, key}) => owner({id: key, project_id: id(row.projectId), number: row.number, goal: row.goal, style: row.style,
      checkpoint_id: checkpoint(row.projectId, row.checkpointCode), client: row.client, state: row.state, goal_met: row.goalMet, summary: row.summaryText,
      resume_step: row.resumeStep, resume_question: row.resumeQuestion, started_at: row.startedAt, last_activity_at: row.lastActivityAt,
      ended_at: row.state === 'ended' ? row.lastActivityAt : null, minutes: row.minutes})),
    notes: f.notes.map(item => owner({id: id(item.note.noteId), project_id: id(item.projectId), checkpoint_id: checkpoint(item.projectId, item.note.checkpointCode),
      session_id: item.sessionId ? id(item.sessionId) : null, concept_id: placed.has(item.conceptId) ? id(item.conceptId) : null, kind: item.note.kind, type: item.note.type,
      front: item.note.front, back: item.note.back, source_id: source(item.projectId, item.note.sourceShort), page_label: item.note.pageLabel, tags: item.note.tags,
      status: item.note.status, origin: item.note.origin})),
    cards: cards.map(({card, note}) => owner({id: id(card.id), note_id: note, ord: card.ord, state: card.state.state, due: card.state.due, stability: card.state.stability,
      difficulty: card.state.difficulty, last_review: card.state.lastReview, step: card.state.step, reps: card.state.reps, lapses: card.state.lapses})),
    reviews: f.reviews.filter(row => known.has(row.cardId)).map(row => owner({card_id: id(row.cardId), reviewed_at: row.reviewedAt, rating: row.rating,
      state_before: row.stateBefore, confidence: row.confidence, duration_ms: row.durationMs, prev: row.prev})),
    misconceptions: f.misconceptions.map(row => owner({id: id(row.id), project_id: id(row.projectId), concept_id: placed.has(row.conceptId) ? id(row.conceptId) : null,
      label: row.label, times: row.times, last_seen_at: row.lastSeenAt})),
    proposals: f.proposals.filter(row => row.kind === 'card').map(row => {
      const from = project(row.projectSlug), session = f.sessions.find(item => item.projectId === from.id && item.number === row.sessionNumber);
      return owner({id: id(row.id), project_id: id(from.id), session_id: session ? id(session.id) : null, kind: row.kind, payload: row.card, reason: row.reason,
        status: 'pending', origin: row.origin, created_at: row.createdAt});
    }),
  };
}

/** One insert per table: the rows travel as JSON, and the table's own types read them. */
export function insertSql(rows) {
  return Object.entries(rows).filter(([, list]) => list.length).map(([table, list]) => {
    const columns = Object.keys(list[0]).join(',');
    const text = JSON.stringify(list), quote = '$walk$';
    if (text.includes(quote)) throw new Error(`rows for ${table} contain ${quote}`);
    return `insert into public.${table}(${columns}) select ${columns} from jsonb_populate_recordset(null::public.${table}, ${quote}${text}${quote}::jsonb);`;
  }).join('\n');
}
