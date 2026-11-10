#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""P05 组合测试：生产采集（真实 hook）→ 唯一转换入口 → 求值。

不是分层单测：采集端由 UI 仓生产入口 ``bindP05Event`` 产出原生记录
（``scripts/p05-ui-capture.ts``，经 vite-node 运行），本文件只做两件事：
1. 调 ``ui_snapshot_to_events()`` 做唯一一次转换；
2. 喂给 ``evaluate_run()`` 判定，并核对三处组合缺口。

边界：生产采集在这里只覆盖 **UI 侧真实 hook**（Node，无浏览器 DOM）。
真实 DOM 的绘制证据由 UI_DOM 窗口另证；``SERVER_SSE`` 仍不由本文件证明。
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from p05_timeline import NOT_RUN, PASS, evaluate_run  # noqa: E402

HERE = Path(__file__).resolve().parent
DEFAULT_UI_REPO = HERE.parents[2] / 'mobile-ai-bank-ui-observation-1102'


def _run_capture(ui_repo: Path, out_path: Path) -> dict:
    """运行 UI 侧生产采集脚本；失败如实返回，不伪造快照。"""
    node = shutil.which('node')
    if node is None:
        return {'status': NOT_RUN, 'reason': 'node 不在 PATH'}
    runner = ui_repo / 'node_modules' / 'vite-node' / 'vite-node.mjs'
    script = ui_repo / 'scripts' / 'p05-ui-capture.ts'
    if not runner.exists() or not script.exists():
        return {'status': NOT_RUN, 'reason': 'vite-node 或采集脚本缺失',
                'runner': str(runner), 'script': str(script)}
    completed = subprocess.run(
        [node, str(runner), str(script), str(out_path)],
        cwd=str(ui_repo), capture_output=True, text=True, timeout=180,
    )
    if completed.returncode != 0 or not out_path.exists():
        return {'status': 'ERROR', 'exitCode': completed.returncode,
                'stdout': completed.stdout, 'stderr': completed.stderr}
    return {'status': 'OK', 'exitCode': completed.returncode,
            'payload': json.loads(out_path.read_text(encoding='utf-8'))}


def _base_evidence(tmp: Path, turns, roots, ctrls=()) -> Path:
    tmp.mkdir(parents=True, exist_ok=True)
    (tmp / 'timeline.json').write_text(
        json.dumps({'session_id': 's1', 'turns': turns}, ensure_ascii=False), encoding='utf-8')
    (tmp / 'root-terminal.json').write_text(
        json.dumps({'events': roots}, ensure_ascii=False), encoding='utf-8')
    (tmp / 'ctrl-signal.json').write_text(
        json.dumps({'events': list(ctrls)}, ensure_ascii=False), encoding='utf-8')
    return tmp


def _attempt(aid, status, model_ms, gateway_ms):
    ident = {'session_id': 's1', 'turn_id': 't1', 'request_id': 'r1', 'trace_id': 'tr1'}
    return {
        'attempt_id': aid, 'status': status,
        'model_stream_end': {**ident, 'layer': 'model_stream_end', 'attempt_id': aid,
                             'at_ms': model_ms, 'monotonic_ms': model_ms},
        'gateway_write': {**ident, 'layer': 'gateway_write', 'attempt_id': aid,
                          'at_ms': gateway_ms, 'monotonic_ms': gateway_ms},
    }


def _root(aid, at_ms, status='completed'):
    return {'session_id': 's1', 'turn_id': 't1', 'request_id': 'r1', 'trace_id': 'tr1',
            'attempt_id': aid, 'status': status, 'at_ms': at_ms, 'monotonic_ms': at_ms}


def _ctrl(at_ms):
    return {'session_id': 's1', 'turn_id': 't1', 'request_id': 'r1', 'trace_id': 'tr1',
            'controller': 1, 'scheduler': 1, 'at_ms': at_ms}


def _fallback_evidence(tmp: Path) -> Path:
    """a1 失败在 400 前写出；a2 写出 700，Root 650 裁定成功。"""
    turns = [{
        'turn_id': 't1', 'request_id': 'r1', 'trace_id': 'tr1',
        'attempts': [_attempt('a1', 'failed', 100, 400), _attempt('a2', 'completed', 600, 700)],
        'cancel': {}, 'root_deadline_reached': False,
    }]
    return _base_evidence(tmp, turns, [_root('a2', 650)], [_ctrl(660)])


def _single_evidence(tmp: Path) -> Path:
    turns = [{
        'turn_id': 't1', 'request_id': 'r1', 'trace_id': 'tr1',
        'attempts': [_attempt('a1', 'completed', 100, 300)],
        'cancel': {}, 'root_deadline_reached': False,
    }]
    return _base_evidence(tmp, turns, [_root('a1', 250)], [_ctrl(260)])


def _evaluate(evidence: Path, snapshot) -> dict:
    return evaluate_run(evidence, clock_offset_bound=[0, 0], ui_snapshot=snapshot)


def _first_turn(report: dict) -> dict:
    return (report.get('turns') or [{}])[0]


def _mismatch_layers(turn: dict) -> list[str]:
    return [item.get('layer') for item in turn.get('window', {}).get('mismatches', [])]


def run_combo(ui_repo: Path, capture_path: Path | None = None) -> dict:
    results = []
    with tempfile.TemporaryDirectory(prefix='p05-combo-') as tmp:
        root = Path(tmp)
        if capture_path is not None:
            captured = {'status': 'OK', 'exitCode': 0,
                        'payload': json.loads(capture_path.read_text(encoding='utf-8'))}
        else:
            captured = _run_capture(ui_repo, root / 'ui-capture.json')
        if captured['status'] != 'OK':
            return {'suite': 'p05-combined', 'casePass': 0, 'caseFail': 1,
                    'capture': captured,
                    'results': [{'id': 'COMBO-CAPTURE', 'caseVerdict': 'FAIL',
                                 'detail': captured}]}
        scenarios = captured['payload']['scenarios']

        def case(case_id, verdict_ok, invariant, detail):
            results.append({'id': case_id,
                            'caseVerdict': PASS if (verdict_ok and invariant) else 'FAIL',
                            'detail': detail})

        # ---- 缺口 3：fallback 正控，到达必须按 Root 所选 a2 关联 ----
        report = _evaluate(_fallback_evidence(root / 'fallback'), scenarios['fallback-attempt'])
        turn = _first_turn(report)
        arrival = turn['window']['layers'].get('ui_arrival') or {}
        render = turn['window']['layers'].get('ui_render') or {}
        case(
            'COMBO-FALLBACK',
            report['verdict'] == PASS,
            arrival.get('attempt_id') == 'a2' and arrival.get('sse_received_at_ms') == 800
            and render.get('attempt_id') == 'a2' and render.get('rendered_at_ms') == 900
            and 'causality_violation' not in report['reasons'],
            {'verdict': report['verdict'], 'reasons': report['reasons'],
             'arrivalAttempt': arrival.get('attempt_id'),
             'arrivalMs': arrival.get('sse_received_at_ms'),
             'renderAttempt': render.get('attempt_id'),
             'renderMs': render.get('rendered_at_ms'),
             'arrivalAttempts': [ item.get('attemptId') for item in
                                  scenarios['fallback-attempt'] if item.get('layer') == 'ui_arrival' ]},
        )

        # ---- 缺口 2：9→8→2 经真实 hook 仍保留原始序号异常 ----
        records = scenarios['seq-regress']
        report = _evaluate(_single_evidence(root / 'seq-regress'), records)
        turn = _first_turn(report)
        arrival_seqs = [item.get('eventSeq') for item in records if item.get('layer') == 'ui_arrival']
        case(
            'COMBO-SEQ',
            report['verdict'] != PASS
            and {'event_seq_regressed'} <= set(report['reasons'])
            and 'ui_cross_layer' in _mismatch_layers(turn),
            arrival_seqs == [9, 8, 2],
            {'verdict': report['verdict'], 'reasons': report['reasons'],
             'arrivalSeqs': arrival_seqs, 'mismatchLayers': _mismatch_layers(turn)},
        )

        # ---- 缺口 1：缺键→补齐→改写，必须标冲突且后续事件不被洗回 ----
        records = scenarios['late-identity-rewrite']
        report = _evaluate(_single_evidence(root / 'late-identity'), records)
        render = next(item for item in records if item.get('layer') == 'ui_render')
        arrival_conflicts = [item.get('conflictKeys') for item in records
                             if item.get('layer') == 'ui_arrival' and item.get('identityConflict')]
        case(
            'COMBO-IDENTITY',
            report['verdict'] != PASS,
            render.get('identityConflict') is True
            and set(render.get('conflictKeys') or []) == {'turn_id', 'request_id', 'trace_id'}
            and arrival_conflicts == [['turn_id', 'request_id', 'trace_id']],
            {'verdict': report['verdict'], 'reasons': report['reasons'],
             'renderConflictKeys': render.get('conflictKeys'),
             'arrivalConflicts': arrival_conflicts},
        )

        # ---- 缺 attempt：不得默认归属 ----
        records = scenarios['missing-attempt']
        report = _evaluate(_single_evidence(root / 'missing-attempt'), records)
        turn = _first_turn(report)
        case(
            'COMBO-MISSING-ATTEMPT',
            report['verdict'] != PASS and 'missing_key' in report['reasons'],
            not (turn['window']['layers'].get('ui_render') or {}).get('attempt_id'),
            {'verdict': report['verdict'], 'reasons': report['reasons'],
             'render': turn['window']['layers'].get('ui_render')},
        )

    passed = sum(1 for item in results if item['caseVerdict'] == PASS)
    return {'suite': 'p05-combined', 'casePass': passed,
            'caseFail': len(results) - passed,
            'capture': {'status': captured['status'], 'exitCode': captured.get('exitCode')},
            'uiRepo': str(ui_repo), 'results': results}


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description='P05 combined capture->convert->evaluate suite')
    parser.add_argument('--ui-repo', default=os.environ.get('P05_UI_REPO', str(DEFAULT_UI_REPO)))
    parser.add_argument('--out', help='write JSON summary to this path')
    parser.add_argument('--capture', help='replay an existing capture JSON instead of running the hook')
    args = parser.parse_args(argv)

    summary = run_combo(Path(args.ui_repo), Path(args.capture) if args.capture else None)
    for item in summary['results']:
        print(f'{item["id"]:<22} {item["caseVerdict"]:<4} {json.dumps(item.get("detail"), ensure_ascii=False)}')
    print(f'\n合计 {len(summary["results"])}：PASS={summary["casePass"]} FAIL={summary["caseFail"]} '
          f'采集={summary["capture"]} 层级=COMBINED(UI hook → 转换 → 求值)')
    if args.out:
        Path(args.out).parent.mkdir(parents=True, exist_ok=True)
        Path(args.out).write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding='utf-8')
    return 0 if summary['caseFail'] == 0 else 1


if __name__ == '__main__':
    sys.exit(main())
