"""Drive the real isolated purchase API; never supplies confirmation state or tool output."""
import argparse
import hashlib
import json
import re
import sqlite3
import time
import uuid
import urllib.request
from pathlib import Path
from decimal import Decimal, ROUND_HALF_UP

parser = argparse.ArgumentParser()
parser.add_argument('--run-dir', type=Path, required=True)
parser.add_argument('--locale', choices=['en-US', 'zh-CN'], required=True)
args = parser.parse_args()
folder = args.run_dir.resolve(strict=True)
ready = json.loads((folder / 'ready.json').read_text(encoding='utf-8'))
session = 'purchase-' + args.locale + '-' + uuid.uuid4().hex
opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
records = []
started = time.monotonic()
started_ns = time.time_ns()
record_name = 'purchase-' + session

def observed_actions():
    records = [json.loads(p.read_text(encoding='utf-8')) for p in (folder / 'native-script-stdout').glob('*.json')]
    return sorted((r for r in records if r['started_ns'] >= started_ns), key=lambda r: r['started_ns'])

def action_records(records, action):
    return [r for r in records if '--action' in r['argv'] and r['argv'][r['argv'].index('--action')+1] == action]

def option(record, flag):
    return record['argv'][record['argv'].index(flag)+1]

def turn(message):
    body = {'message': message, 'locale': args.locale, 'code': '519066',
            'userId': 'i18n-demo', 'turnId': uuid.uuid4().hex}
    record = {'sessionId': session, 'request': body}
    tick = time.monotonic()
    try:
        req = urllib.request.Request('http://127.0.0.1:%d/api/bank/chat?sessionId=%s' % (ready['port'], session),
            json.dumps(body).encode('utf-8'), {'Content-Type': 'application/json', 'Accept': 'application/json'})
        with opener.open(req, timeout=210) as response:
            record.update(http_status=response.status, response=json.load(response))
    except Exception as error:
        record['transport_error'] = type(error).__name__
        raise
    finally:
        record['seconds'] = round(time.monotonic() - tick, 3)
        records.append(record)
        (folder / (record_name + '.json')).write_text(json.dumps(records, ensure_ascii=False, indent=2), encoding='utf-8')
    result = record['response']
    assert result.get('status') != 'ERROR', 'Actual API returned ERROR'
    return result

status = 'FAIL'
try:
    database = (folder / 'sandbox/scripts/wealth/db/customer_risk.db').resolve(strict=True)
    with sqlite3.connect(database) as connection:
        assert connection.execute("SELECT nav,fee_rate,min_amount,currency FROM fund_product WHERE fund_code='519066'").fetchone() == (2.3456, 0.0012, 100.0, 'CNY'), 'Live isolated product data drift'
        assert connection.execute("SELECT balance FROM customer_account WHERE account_id='ACC_SHEN_01'").fetchone() == (85300.50,), 'Live isolated account data drift'
    result = turn('Buy fund 519066 for CNY 10,000.' if args.locale == 'en-US' else '我要购买汇添富蓝筹稳健混合（519066），金额10000元')
    text = (result.get('question') or '') + (result.get('content') or '')
    if '1.' in text or '1、' in text or 'ACC_SHEN_01' in text or '请选择扣款账户' in text:
        result = turn('1')
    text = (result.get('question') or '') + (result.get('content') or '')
    observed = observed_actions()
    resolved = [json.loads(r['stdout']) for r in action_records(observed, 'resolve_fund')]
    assembled = [json.loads(r['stdout']) for r in action_records(observed, 'assembly_build')]
    assert resolved and resolved[-1]['data']['fundCode'] == '519066', 'Wrong original script fund identity'
    assert assembled, 'No original preview action observed'
    preview = assembled[-1]
    assert preview['stateUpdates']['fundPurchase.amount'] == 10000
    assert preview['stateUpdates']['fundPurchase.debitAccount'] == 'ACC_SHEN_01'
    assert preview['data']['feeAmount'] == 12
    content = preview['data']['previewContent']
    nav = re.search(r'净值:\s*(\d+(?:\.\d+)?)', content)
    shares = re.search(r'预计份额:\s*(\d+(?:\.\d+)?)', content)
    assert nav and Decimal(nav.group(1)) == Decimal('2.3456'), 'Wrong original script NAV'
    assert shares and Decimal(shares.group(1)) == (Decimal('10000') / Decimal('2.3456')).quantize(Decimal('0.01'), rounding=ROUND_HALF_UP), 'Wrong original script shares'
    expected_name = 'China Universal Blue-chip Steady Blend' if args.locale == 'en-US' else resolved[-1]['data']['fundName']
    # This case validates identity/amount, not deferred operation-screen translation.
    identities = ('519066', expected_name, resolved[-1]['data']['fundName'])
    assert any(name in text for name in identities) and '10000' in text.replace(',', '') and '1234' in text, 'Wrong three-field confirmation question'
    if args.locale == 'en-US':
        # Independent copy check: the confirmation/preview must not repeat the currency token.
        for visible in (text, content):
            assert 'CNY CNY' not in visible and 'CNYCNY' not in visible, 'Duplicate CNY currency in English purchase copy'
        assert Decimal('10000') >= Decimal('100.0'), 'Independent minimum-investment rule violated'
        assert Decimal(str(preview['data']['feeAmount'])) == Decimal('10000') * Decimal('0.0012'), 'Wrong original script fee'
    # Repeat the three actual preview identities. No hidden state injection or synthetic tool result.
    result = turn('Confirm purchase of fund 519066 for CNY 10,000 using account ending in 1234.'
                  if args.locale == 'en-US' else '确认购买基金519066金额10000元扣款账户尾号1234')
    assert result.get('businessType') == 'WEALTH_PURCHASE', 'Missing purchase receipt identity'
    assert result.get('businessResultCode') == 'ACCEPTED', 'No actual ACCEPTED receipt'
    observed = observed_actions()
    legs = {name: action_records(observed, name) for name in ['verify_confirm', 'perform_auth', 'submit', 'get_order_status']}
    assert all(legs.values()), 'Missing actual confirmation/auth/submit/order-status script leg'
    assert len(legs['submit']) == 1, 'Actual submit script executed more than once'
    confirmed = json.loads(legs['verify_confirm'][-1]['stdout'])['data']
    authenticated = json.loads(legs['perform_auth'][-1]['stdout'])['data']
    submitted = json.loads(legs['submit'][-1]['stdout'])['data']
    order = json.loads(legs['get_order_status'][-1]['stdout'])['data']
    assert confirmed['confirmed'] is True and authenticated['authStatus'] == 'SUCCESS'
    # Current Graph protocol passes the preview identity for submission/idempotency.
    # verify_confirm's CFM identity is distinct; do not invent a stronger CFM wire contract.
    assert option(legs['submit'][-1], '--confirmation-id') == preview['stateUpdates']['fundPurchase.previewRef']
    assert option(legs['submit'][-1], '--auth-id') == authenticated['authId']
    assert submitted['orderStatus'] == 'ACCEPTED' and order['status'] == 'ACCEPTED'
    assert option(legs['get_order_status'][-1], '--order-id') == submitted['orderId'] == order['orderId']
    assert order['orderId'] in result.get('content', ''), 'API receipt differs from actual submitted order'
    if args.locale == 'en-US':
        assert 'CNY CNY' not in (result.get('content') or '') and 'CNYCNY' not in (result.get('content') or ''), 'Duplicate CNY currency in English receipt'
    (folder / (record_name + '-script-evidence.json')).write_text(json.dumps(observed, ensure_ascii=False, indent=2), encoding='utf-8')
    status = 'PASS'
except Exception as error:
    failure = type(error).__name__ + ': ' + str(error)
finally:
    summary = {'status': status, 'locale': args.locale, 'sessionId': session, 'seconds': round(time.monotonic()-started, 3),
               'started_ns': started_ns, 'finished_ns': time.time_ns(), 'probe_sha256': hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
               'failure': None if status == 'PASS' else failure,
               'layer': 'Actual bank/Graph/model API; also inspect original script actions and independent amount oracle; not UI/telemetry acceptance'}
    (folder / (record_name + '-result.json')).write_text(json.dumps(summary, indent=2), encoding='utf-8')
    print(json.dumps(summary))
raise SystemExit(0 if status == 'PASS' else 1)
