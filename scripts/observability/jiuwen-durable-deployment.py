"""Generate the bounded, public 137 deployment declaration; never provision secrets or start services."""
import hashlib
import json
import re
import copy
import base64


ROLES = ('intent', 'balance', 'transfer', 'wealth-advisor', 'wealth-purchase', 'general-assistant')
AGENTS = {'intent': 'intent-bank-router', **{role: role + '-agent' for role in ROLES[1:]}}
SYSTEM = 'mobile-bank-jiuwen-java'
OWNER = 'mobile-bank-jiuwen-java-e2e'
REALM = 'jiuwen-p02-137'


def endpoint_digest(ports):
    expected = {*ROLES, 'reranker', 'gateway', 'backend', 'collectorGrpc', 'collectorHttp',
                'collectorPrometheus', 'collectorHealth', 'collectorTelemetry',
                'mobile', 'observability', 'redis'}
    if (not isinstance(ports, dict) or set(ports) != expected
            or any(type(v) is not int or not 1024 <= v <= 65535 for v in ports.values())
            or len(set(ports.values())) != len(ports)):
        raise RuntimeError('DURABLE_ENDPOINT_SET_INVALID')
    return hashlib.sha256(json.dumps(ports, sort_keys=True, separators=(',', ':')).encode('utf-8')).hexdigest()


def public_profile(ports, epoch, stream_archive_version=None, input_source_mode=None, diagnostic_budget_millis=None,
                   restricted_recovery_version=None):
    if not isinstance(epoch, str) or not re.fullmatch('[0-9a-f]{64}', epoch):
        raise RuntimeError('DURABLE_ENABLE_EPOCH_INVALID')
    profile = {'schema': 1, 'profileId': 'jiuwen-p02-137-no-money', 'systemKey': SYSTEM,
            'owner': OWNER, 'realm': REALM, 'enableEpoch': epoch, 'terminalBudgetMillis': 5000,
            'endpointProfileSha256': endpoint_digest(ports)}
    if stream_archive_version is not None:
        if stream_archive_version != 'BUSINESS_ARTIFACTS_V2':
            raise RuntimeError('DURABLE_ARCHIVE_VERSION_INVALID')
        profile.update(schema=2, profileId='jiuwen-p02-139-no-money', realm='jiuwen-p02-139',
                       streamArchiveVersion=stream_archive_version)
    if input_source_mode is not None or diagnostic_budget_millis is not None:
        if (stream_archive_version != 'BUSINESS_ARTIFACTS_V2'
                or input_source_mode != 'DELAY_REMOTE_FINAL_V2'
                or type(diagnostic_budget_millis) is not int
                or not 0 < diagnostic_budget_millis <= 86400000):
            raise RuntimeError('DURABLE_INPUT_SOURCE_PROFILE_INVALID')
        profile.update(schema=3, profileId='jiuwen-p02-141-no-money', realm='jiuwen-p02-141',
                       inputSourceMode=input_source_mode, diagnosticBudgetMillis=diagnostic_budget_millis)
    if restricted_recovery_version is not None:
        if restricted_recovery_version != 'BANK_PREPARED_V1' or profile['schema'] != 3:
            raise RuntimeError('DURABLE_RESTRICTED_RECOVERY_PROFILE_INVALID')
        profile.update(schema=4, profileId='jiuwen-p02-142-restricted-transfer', realm='jiuwen-p02-142',
                       restrictedRecoveryVersion=restricted_recovery_version)
    return profile


def agent_properties(profile, ports, role):
    if (not isinstance(profile, dict) or role not in ROLES
            or type(profile.get('schema')) is not int
            or type(profile.get('terminalBudgetMillis')) is not int
            or profile != public_profile(ports, profile.get('enableEpoch'), profile.get('streamArchiveVersion'),
                                         profile.get('inputSourceMode'), profile.get('diagnosticBudgetMillis'),
                                         profile.get('restrictedRecoveryVersion'))):
        raise RuntimeError('DURABLE_PROFILE_INVALID')

    def domain(agent_role):
        return {'realm': profile['realm'], 'system': SYSTEM, 'agent': AGENTS[agent_role],
                'owner': OWNER, 'enable-epoch': profile['enableEpoch']}

    pairs, key_env, active, credentials = [], {}, {}, {}
    for leaf in (ROLES[1:] if role == 'intent' else (role,)):
        prefix = {1: 'JIUWEN_PUSH_137_', 2: 'JIUWEN_PUSH_139_', 3: 'JIUWEN_PUSH_141_',
                  4: 'JIUWEN_PUSH_142_'}[profile['schema']] + leaf.upper().replace('-', '_')
        request, receipt, credential = (leaf + '-' + suffix for suffix in ('request', 'receipt', 'authorization'))
        for reference, suffix in ((request, 'REQUEST'), (receipt, 'RECEIPT')):
            key_env[reference] = {'k1': prefix + '_' + suffix + '_K1'}
            active[reference] = 'k1'
        credentials[credential] = prefix + '_AUTHORIZATION'
        peer = {'realm': profile['realm'], 'agent': AGENTS['intent'], 'route-id': leaf + '-to-intent',
                'config-version': {1: 'p137-v1', 2: 'p139-v2', 3: 'p141-source-v2',
                                   4: 'p142-restricted-v1'}[profile['schema']],
                'callback-uri': 'http://127.0.0.1:' + str(ports['intent']) + '/a2a/push-notifications/callback',
                'credential-ref': credential, 'request-key-ref': request, 'receipt-key-ref': receipt}
        pairs.append({'sender': domain(leaf), 'receiver': peer, 'protocol': 1})
    target = {'local': domain(role), 'pairs': pairs, 'key-environment-by-reference-and-id': key_env,
              'active-key-id-by-reference': active, 'credential-environment-by-reference': credentials}
    result = {'openjiuwen': {'service': {'a2a': {
        'callback-allowed-hosts': ['127.0.0.1'],
        'terminal-delivery': {'enabled': True, 'system-key': SYSTEM, 'agent-id': AGENTS[role],
                              'owner': OWNER, 'profile': 'ROOT' if role == 'intent' else 'SDK_ONLY',
                              'timeout-millis': 5000, 'recovery': {'enabled': True}},
        'durable-push': {'enabled': True, 'bindings-ref': 'deploymentDurablePushBindings',
                         'role': 'RECEIVER' if role == 'intent' else 'SENDER',
                         'require-callback': role != 'intent',
                         'deployment': {'enabled': True, 'targets': [target]}}
    }}}}
    if profile['schema'] >= 2:
        result['openjiuwen']['service']['a2a']['stream-archive-version'] = profile['streamArchiveVersion']
    if profile['schema'] >= 3 and role == 'intent':
        result['openjiuwen']['service']['otel'] = {'session-events': {'input-turns': {
            'source-mode': profile['inputSourceMode'],
            'diagnostic-budget': str(profile['diagnosticBudgetMillis']) + 'ms'}}}
    if profile['schema'] == 4:
        enabled = role == 'intent'
        result['bank'] = {'restricted-recovery': {'enabled': enabled}}
        original_wait = {'enabled': enabled}
        if enabled:
            original_wait.update({'system-key': SYSTEM, 'producer': OWNER})
        result['openjiuwen']['service']['a2a']['original-wait'] = original_wait
    return result


def required_environment(profile, ports, role):
    target = agent_properties(profile, ports, role)['openjiuwen']['service']['a2a']['durable-push']['deployment']['targets'][0]
    names = {value for keys in target['key-environment-by-reference-and-id'].values() for value in keys.values()}
    return sorted(names | set(target['credential-environment-by-reference'].values()))


def collector_configuration(source, ports):
    """Copy the SHA-qualified collector settings, changing deployment endpoints only."""
    endpoint_digest(ports)
    config = copy.deepcopy(source)
    config['receivers']['otlp']['protocols']['grpc']['endpoint'] = '127.0.0.1:' + str(ports['collectorGrpc'])
    config['receivers']['otlp']['protocols']['http']['endpoint'] = '127.0.0.1:' + str(ports['collectorHttp'])
    config['exporters']['otlp_http/json_backend']['endpoint'] = 'http://127.0.0.1:' + str(ports['backend'])
    config['exporters']['prometheus']['endpoint'] = '127.0.0.1:' + str(ports['collectorPrometheus'])
    config['extensions']['health_check']['endpoint'] = '127.0.0.1:' + str(ports['collectorHealth'])
    prometheus = config['service']['telemetry']['metrics']['readers'][0]['pull']['exporter']['prometheus']
    prometheus.update(host='127.0.0.1', port=ports['collectorTelemetry'])
    return config


def validate_collector_configuration(config, ports):
    try:
        canonical = collector_configuration(config, ports)
        if canonical != config:
            raise ValueError('COLLECTOR_ENDPOINT_DIFFERENCE')
    except (KeyError, IndexError, TypeError, ValueError):
        raise RuntimeError('NATIVE_COLLECTOR_ENDPOINT_MISMATCH') from None


def prepare_agent_environment(profile, ports, role, command, environment):
    properties = agent_properties(profile, ports, role)
    normalize = lambda name: ''.join(c.lower() for c in name if c.isalnum())
    prefixes = ('openjiuwenservicea2adurablepush', 'openjiuwenservicea2aterminaldelivery',
                'openjiuwenservicea2acallbackallowedhosts', 'openjiuwenservicea2astreamarchiveversion',
                'openjiuwenserviceotelsessioneventsinputturnssourcemode',
                 'openjiuwenserviceotelsessioneventsinputturnsdiagnosticbudget',
                 'bankrestrictedrecovery', 'openjiuwenservicea2aoriginalwait')
    if any(normalize(key) == 'springapplicationjson' for key in environment):
        raise RuntimeError('DURABLE_APPLICATION_JSON_CONFLICT')
    for arg in command:
        if arg.startswith('--') or arg.lower().startswith('-d'):
            key = normalize(arg[2:].split('=', 1)[0])
            if key.startswith(prefixes) or key == 'springapplicationjson':
                raise RuntimeError('DURABLE_COMMAND_OVERRIDE')
    for name in required_environment(profile, ports, role):
        value = environment.get(name)
        if name.endswith('_AUTHORIZATION'):
            valid = (isinstance(value, str) and 0 < len(value) <= 4096 and value == value.strip()
                     and all(32 <= ord(c) <= 126 for c in value))
        else:
            valid = isinstance(value, str) and len(value) <= 256 and re.fullmatch('[A-Za-z0-9_-]+', value)
            if valid:
                try:
                    decoded = base64.urlsafe_b64decode(value + '=' * (-len(value) % 4))
                    valid = 32 <= len(decoded) <= 128 and base64.urlsafe_b64encode(decoded).decode().rstrip('=') == value
                except ValueError:
                    valid = False
        if not valid:
            raise RuntimeError('DURABLE_CONTROLLED_ENVIRONMENT_REQUIRED')
    result = {key: value for key, value in environment.items() if not normalize(key).startswith(prefixes)}
    result['SPRING_APPLICATION_JSON'] = json.dumps(properties, separators=(',', ':'))
    return result
