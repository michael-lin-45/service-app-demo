# -*- coding: utf-8 -*-
"""把本地构建好的 UI 产物部署到云端 nginx 静态目录。

背景：云端**没有 UI 源码 checkout**（`/opt/bank/ui` 只是产物目录），
所以 UI 只能「本地构建 → 上传」。前端产物不入库，务必先 `npm run build`。

用法
----
    # 本地先构建
    npm --prefix D:/GitHub/mobile-ai-bank-ui run build

    python scripts/deploy/deploy-ui.py --plan-only     # 本地列出文件及哈希
    python scripts/deploy/deploy-ui.py                 # 使用独立 UI 仓的 dist
    python scripts/deploy/deploy-ui.py --dist D:/path/to/dist
    python scripts/deploy/deploy-ui.py --dry-run       # 只校验上传，不切换

为什么用「临时目录 → sha256 校验 → 原子 rename」而不是就地覆盖
------------------------------------------------------------
`index.html` 引用的 `assets/index-<hash>.js` 是**按内容 hash 命名**的。
若先换 index.html、再慢慢传 js，中间那几秒页面会去请求尚不存在的
新 hash 资源 ⇒ **白屏**。先整体落到临时目录、逐文件校验 sha256、
再 rename 整个目录，这个窗口为 0。

★ 两个必须记住的点（0917 实测踩到）
  1. 临时目录**不能用 sudo 创建**：`sudo mkdir` 建出来属主 root、权限 755，
     随后以 ubuntu 身份 scp 会直接 `Permission denied`。
     只有「清理可能残留的 root 目录」这一步需要 sudo。
  2. 校验不通过时**必须在替换前退出**，让 `/opt/bank/ui` 保持原样 ——
     这就是本脚本把校验放在 rename 之前的原因。

回滚：脚本会打印备份目录，`mv` 回去即可（见结尾输出）。
"""
import argparse
import hashlib
import importlib.util
import os
import sys
import time
from pathlib import Path

sys.stdout.reconfigure(encoding="utf-8", errors="replace")

HERE = os.path.dirname(os.path.abspath(__file__))


def _load_srv():
    spec = importlib.util.spec_from_file_location("srv", os.path.join(HERE, "srv.py"))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


REPO_ROOT = Path(__file__).resolve().parents[2]
UI_CHECKOUT = next(
    (parent / "mobile-ai-bank-ui" for parent in REPO_ROOT.parents
     if (parent / "mobile-ai-bank-ui" / "package.json").is_file()),
    REPO_ROOT.parent / "mobile-ai-bank-ui",
)
DEFAULT_DIST = str(UI_CHECKOUT / "dist")
DEFAULT_REMOTE = "/opt/bank/ui"
REMOTE_TMP = "/tmp/ui-new"


def local_sha(path):
    with open(path, "rb") as fh:
        return hashlib.sha256(fh.read()).hexdigest()


def collect(dist):
    """返回 [(仓库内相对路径, 本地绝对路径)]，index.html 在前。"""
    items = []
    index = os.path.join(dist, "index.html")
    if not os.path.isfile(index):
        raise SystemExit("找不到 %s —— 请先在独立 UI 仓执行 npm run build，或用 --dist 指定制品" % index)
    items.append(("index.html", index))
    for root, _dirs, files in os.walk(dist):
        for name in sorted(files):
            full = os.path.join(root, name)
            rel = os.path.relpath(full, dist).replace("\\", "/")
            if rel == "index.html":
                continue
            items.append((rel, full))
    return items


def show(srv, label, cmd, sudo=True, timeout=180):
    print("\n-- " + label)
    r = srv.ssh(cmd, sudo=sudo, timeout=timeout)
    if r.stdout:
        print(r.stdout.rstrip())
    noise = srv._strip_known_hosts_noise(r.stderr)
    if noise:
        print("[stderr] " + noise)
    print("[exit %s]" % r.returncode)
    return r


def main():
    ap = argparse.ArgumentParser(description="部署 UI 产物到云端静态目录（原子替换）")
    ap.add_argument("--dist", default=DEFAULT_DIST, help="本地 dist 目录（默认 %(default)s）")
    ap.add_argument("--remote", default=DEFAULT_REMOTE, help="云端静态目录")
    ap.add_argument("--dry-run", action="store_true", help="只上传+校验，不切换")
    ap.add_argument("--plan-only", action="store_true", help="只在本地检查构建产物并列出哈希")
    args = ap.parse_args()

    dist = args.dist.replace("\\", "/")
    stamp = time.strftime("%m%d-%H%M%S")
    items = collect(dist)

    print("=" * 72)
    print("本地 dist : %s" % dist)
    print("云端目录  : %s" % args.remote)
    print("文件数    : %d" % len(items))
    print("=" * 72)

    expect = {}
    for rel, full in items:
        expect[rel] = local_sha(full)
        print("  %-40s %8d  %s" % (rel, os.path.getsize(full), expect[rel][:16]))

    if args.plan_only:
        return 0

    srv = _load_srv()

    # 1. 清理 + 以 ubuntu 身份建临时目录（不要 sudo，见模块 docstring）
    show(srv, "清理旧临时目录", f"rm -rf {REMOTE_TMP} && echo cleaned")
    show(srv, "建临时目录（ubuntu 身份）",
         f"mkdir -p {REMOTE_TMP} && id -un && ls -lad {REMOTE_TMP}", sudo=False)

    # 2. 上传（保持相对目录结构）
    remote_dirs = sorted({os.path.dirname(rel) for rel, _ in items if os.path.dirname(rel)})
    for d in remote_dirs:
        srv.ssh(f"mkdir -p {REMOTE_TMP}/{d}", sudo=False, timeout=60)
    for rel, full in items:
        r = srv.scp_upload(full, f"{REMOTE_TMP}/{rel}")
        err = srv._strip_known_hosts_noise(r.stderr)
        print("  scp %-40s exit=%s %s" % (rel, r.returncode, err))

    # 3. 校验：sha256 逐个比对，不一致**在替换前**退出
    r = srv.ssh(f"cd {REMOTE_TMP} && sha256sum $(find . -type f | sort)", sudo=True, timeout=120)
    remote_sha = {}
    for line in (r.stdout or "").splitlines():
        parts = line.split()
        if len(parts) >= 2:
            remote_sha[parts[1].lstrip("./")] = parts[0]
    mismatch = [k for k, v in expect.items() if remote_sha.get(k) != v]
    print("\n[校验] " + ("全部一致 ✅" if not mismatch else "不一致 ❌ %s" % mismatch))
    for k, v in expect.items():
        ok = "==" if remote_sha.get(k) == v else "!="
        print("  %-40s local=%s %s remote=%s" % (k, v[:16], ok, (remote_sha.get(k) or "(missing)")[:16]))
    if mismatch:
        print("\n!! 校验失败，中止替换 —— %s 保持原样" % args.remote)
        return 1

    if args.dry_run:
        print("\n-- dry-run：已完成上传与校验，跳过替换")
        return 0

    # 4. 原子替换 + HTTP 层探测
    show(srv, "原子替换",
         f"set -e; rm -rf {args.remote}.new; mv {REMOTE_TMP} {args.remote}.new; "
         f"chmod -R a+rX {args.remote}.new; "
         f"if [ -e {args.remote} ]; then mv {args.remote} {args.remote}.bak-{stamp}; fi; "
         f"mv {args.remote}.new {args.remote}; "
         f"ls -la {args.remote}")

    probe = "curl -s -o /dev/null -w 'index=%{http_code}\\n' http://127.0.0.1/ ; "
    probe += ("for f in $(cd %s && find . -type f | sed 's|^\\./||'); do "
              "case \"$f\" in index.html) u=/;; *) u=/$f;; esac; "
              "curl -s -o /dev/null -w \"$f=%{http_code}\\n\" http://127.0.0.1$u; done") % args.remote
    show(srv, "HTTP 可达性", probe)

    print("\n" + "=" * 72)
    print("回滚命令：mv %s.bak-%s %s" % (args.remote, stamp, args.remote))
    print("=" * 72)
    return 0


if __name__ == "__main__":
    sys.exit(main())
