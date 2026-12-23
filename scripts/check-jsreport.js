// Run on loopback inside the candidate image. Only synthetic, inert content.
'use strict';
const assert = require('node:assert/strict');

async function check() {
  const { JSREPORT_USERNAME, JSREPORT_PASSWORD } = process.env;
  const authorization = 'Basic ' + Buffer.from(JSREPORT_USERNAME + ':' + JSREPORT_PASSWORD).toString('base64');
  const body = JSON.stringify({
    template: { engine: 'handlebars', recipe: 'chrome-pdf', content: '<p>{{title}}</p>' },
    data: { title: 'Example' },
  });
  const render = (auth) => fetch('http://127.0.0.1:5488/api/report', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', ...(auth && { Authorization: auth }) },
    body,
    redirect: 'manual',
    signal: AbortSignal.timeout(60000),
  });
  const anonymous = await render();
  assert.ok([401, 403].includes(anonymous.status), 'Anonymous rendering must be denied');
  const invalid = await render('Basic ' + Buffer.from('invalid:invalid').toString('base64'));
  assert.ok([401, 403].includes(invalid.status), 'Invalid credentials must be denied');
  const pdf = await render(authorization);
  assert.equal(pdf.status, 200);
  assert.ok(Buffer.from(await pdf.arrayBuffer()).subarray(0, 5).equals(Buffer.from('%PDF-')));
}

check().catch(() => {
  console.error('Renderer smoke test failed');
  process.exit(1);
});
