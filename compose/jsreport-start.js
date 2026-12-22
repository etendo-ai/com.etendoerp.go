'use strict';

// Keep the service credential out of image layers, command lines, child environments
// and startup errors. No browser session needs to survive a renderer restart.
const { randomBytes } = require('node:crypto');

async function main() {
  const { JSREPORT_USERNAME: username, JSREPORT_PASSWORD: password } = process.env;
  delete process.env.JSREPORT_USERNAME;
  delete process.env.JSREPORT_PASSWORD;
  if (!username?.trim() || !password?.trim() || username.includes(':') ||
      username !== username.trim() || password !== password.trim()) {
    console.error('Set a valid JSREPORT_USERNAME and JSREPORT_PASSWORD.');
    process.exit(1);
  }

  if (process.argv[2] === '--healthcheck') {
    const token = Buffer.from(username + ':' + password).toString('base64');
    const response = await fetch('http://127.0.0.1:5488/api/ping', {
      headers: { Authorization: 'Basic ' + token },
      signal: AbortSignal.timeout(2000),
      redirect: 'error',
    });
    process.exit(response.ok ? 0 : 1);
  }

  const reporter = require('jsreport')({
    extensions: {
      authentication: {
        enabled: true,
        admin: { username, password },
        cookieSession: { secret: randomBytes(32).toString('hex') },
      },
    },
  });
  await reporter.init();
}

main().catch(() => {
  console.error('jsreport initialization or health check failed.');
  process.exit(1);
});
