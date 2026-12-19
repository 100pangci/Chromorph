globalThis.frameNonce = crypto.randomUUID();
const marks = document.documentElement.dataset;
marks.start = String(performance.now());
marks.order = (marks.order || '') + 'start,';
marks.count = String(Number(marks.count || 0) + 1);
