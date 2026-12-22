# @covers compose/jsreport.config.json
# @covers compose/com.etendoerp.go.yml
"""Guard the renderer's deployment defaults without starting a service."""

import json
from pathlib import Path
import unittest

COMPOSE = Path(__file__).resolve().parents[1] / 'compose'


class JsreportConfigurationTest(unittest.TestCase):
    def test_rendering_requires_authentication_and_sandbox(self):
        config = json.loads((COMPOSE / 'jsreport.config.json').read_text())
        self.assertIs(config['extensions']['authentication']['enabled'], True)
        self.assertNotIn('admin', config['extensions']['authentication'])
        self.assertIs(config['trustUserCode'], False)
        self.assertEqual(config['sandbox']['allowedModules'], [])
        self.assertNotIn('allowedFiles', config['extensions'].get('assets', {}))
        self.assertNotEqual(config.get('templatingEngines', {}).get('strategy'), 'in-process')

    def test_compose_never_publishes_service_or_mounts_application_data(self):
        compose = (COMPOSE / 'com.etendoerp.go.yml').read_text()
        self.assertNotRegex(compose, r'(?m)^\s*(ports|network_mode|volumes):')
        for name in ('JSREPORT_USERNAME', 'JSREPORT_PASSWORD'):
            self.assertIn('${' + name + ':?', compose)

    def test_host_development_overlay_binds_loopback_only(self):
        overlay = (COMPOSE / 'jsreport-local.yaml').read_text()
        ports = [line.strip() for line in overlay.splitlines() if line.strip().startswith('-')]
        self.assertEqual(ports, ['- "127.0.0.1:${JSREPORT_PORT:-5488}:5488"'])


class JsreportRolloutTest(unittest.TestCase):
    def run_rollout(self, branch, **flags):
        import os
        import subprocess
        # No binaries on PATH. Shell functions record exactly what would be promoted.
        script = COMPOSE.parent / 'scripts' / 'promote-jsreport.sh'
        result = subprocess.run(
            ['/bin/bash', '-c', '''
                docker() { echo "docker $*"; }
                aws() { echo "aws $*"; }
                source "$1"
            ''', 'test', os.fspath(script)],
            env={'PATH': '/nonexistent', 'GITHUB_REF_NAME': branch, 'AWS_REGION': 'test',
                 'ECR_REGISTRY': 'registry.example', 'ECR_REPO': 'test/jsreport',
                 'JSREPORT_CANDIDATE': 'registry.example/test/jsreport:sha-test', **flags},
            text=True, capture_output=True, check=True)
        return [line for line in result.stdout.splitlines() if line.startswith(('docker ', 'aws '))]

    def test_candidates_are_always_smoked_and_published_before_promotion(self):
        workflow = (COMPOSE.parent / '.github/workflows/build-jsreport.yml').read_text()
        self.assertLess(workflow.index('scripts/check-jsreport.js'), workflow.index('docker push'))
        self.assertLess(workflow.index('docker push "$JSREPORT_CANDIDATE"'),
                        workflow.index('bash scripts/promote-jsreport.sh'))
        self.assertIn('${GITHUB_SHA}', workflow)
        self.assertNotIn('aws ecs update-service', workflow)
        self.assertEqual(workflow.count('docker push'), 1)

    def test_missing_false_and_wrong_environment_never_promote(self):
        self.assertEqual(self.run_rollout('develop'), [])
        self.assertEqual(self.run_rollout('develop', JSREPORT_STAGING_PRIVATE_READY='false'), [])
        self.assertEqual(self.run_rollout('develop', JSREPORT_EXPERIMENTAL_PRIVATE_READY='true'), [])
        self.assertEqual(self.run_rollout('experiment', JSREPORT_STAGING_PRIVATE_READY='true'), [])

    def test_explicit_readiness_promotes_only_the_intended_environment(self):
        for ref, flag, cluster in [
                ('develop', 'JSREPORT_STAGING_PRIVATE_READY', 'etendo-staging'),
                ('epic/example', 'JSREPORT_EXPERIMENTAL_PRIVATE_READY', 'etendo-experimental')]:
            image = 'registry.example/test/jsreport:' + ref.replace('/', '-')
            self.assertEqual(self.run_rollout(ref, **{flag: 'true'}), [
                'docker tag registry.example/test/jsreport:sha-test ' + image,
                'docker push ' + image,
                'aws ecs update-service --cluster ' + cluster +
                ' --service jsreport-service --force-new-deployment --region test',
            ])
