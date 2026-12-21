# -*- coding: utf-8 -*-
"""云端 Lighthouse 服务器的 SSH 助手（从 tmp/debug/srv.py 提升，0915）。

用途：在本地脚本里执行远端命令，免去每次手拼 ssh 参数。

部署前设置 OBS_HOST 为目标主机或 user@host。未指定时拒绝执行 SSH 和 SCP。

命令行：
    python scripts/deploy/srv.py "systemctl is-active bank-app"
    python scripts/deploy/srv.py --sudo "cat /etc/nginx/sites-available/bank-demo"

作为模块：
    import sys, os
    sys.path.insert(0, os.path.join(REPO, "scripts", "deploy"))
    from srv import ssh
    r = ssh("systemctl is-active bank-app", sudo=True)   # -> CompletedProcess

★ 为什么提升出 tmp/：`tmp/` 被 .gitignore 整体忽略，脚本放那里换机器/清 tmp 就丢。
  本次已实际踩到 —— 含 gzip 段的 nginx 站点配置只存在于本机 tmp/ 里。

★ 二进制路径策略：本机（Windows + WorkBuddy）的 `ssh`/`scp` **不在 PATH**，
  bash 环境的部分内建命令也不可用，故：
    1) 优先读环境变量 OBS_SSH_BIN / OBS_SCP_BIN（换机器最省事）
    2) 其次 shutil.which
    3) 最后兜底搜 WorkBuddy 托管 PortableGit（版本号用通配，避免写死 1.2.0）
"""
import glob
import os
import shutil
import subprocess
import sys

# 连接目标必须由本次部署显式指定。
KEY = os.environ.get("OBS_SSH_KEY", os.path.expanduser("~/.ssh/lighthouse_new"))

OPTS = [
    "-o", "BatchMode=yes",
    "-o", "StrictHostKeyChecking=no",
    "-o", "UserKnownHostsFile=/dev/null",
    "-i", KEY,
]


def _find_binary(name):
    """定位 ssh/scp 可执行文件。"""
    override = os.environ.get("OBS_%s_BIN" % name.upper())
    if override:
        return override
    found = shutil.which(name)
    if found:
        return found
    patterns = [
        os.path.join(os.path.expanduser("~"), ".workbuddy", "binaries", "PortableGit",
                     "versions", "*", "usr", "bin", name + ".exe"),
        r"C:\Program Files\Git\usr\bin\%s.exe" % name,
        r"C:\Program Files (x86)\Git\usr\bin\%s.exe" % name,
    ]
    for pattern in patterns:
        hits = sorted(glob.glob(pattern))
        if hits:
            return hits[-1]
    raise FileNotFoundError(
        "找不到 %s；请设置环境变量 OBS_%s_BIN 指向可执行文件" % (name, name.upper())
    )


SSH = _find_binary("ssh")
SCP = _find_binary("scp")


def _deployment_host():
    host = os.environ.get("OBS_HOST", "").strip()
    if not host or host.startswith("-") or any(ch.isspace() for ch in host):
        raise ValueError("请设置 OBS_HOST 为单个 SSH 主机名或 user@host")
    return host


def ssh(cmd, sudo=False, timeout=600):
    """在云端执行命令，返回 CompletedProcess（stdout/stderr/returncode）。

    sudo=True 时包一层 `sudo -n bash -lc`：-n 保证不会挂在密码提示上，
    -l 保证拿到完整 PATH（远端脚本里常依赖 /usr/sbin 等目录）。
    """
    if sudo:
        cmd = "sudo -n bash -lc " + "'" + cmd.replace("'", "'\\''") + "'"
    return subprocess.run([SSH] + OPTS + [_deployment_host(), cmd],
                          capture_output=True, text=True,
                          encoding="utf-8", errors="replace", timeout=timeout)


def scp_upload(local, remote, timeout=1800):
    """上传单个文件到云端，返回 CompletedProcess。

    ★ 路径不要含空格；Windows 下调用方需保证 MSYS_NO_PATHCONV=1，
      否则 MSYS 会把 `D:/...` 当成 POSIX 路径改写掉。
    """
    env = dict(os.environ)
    env.setdefault("MSYS_NO_PATHCONV", "1")
    return subprocess.run([SCP, "-q"] + OPTS + [local, "%s:%s" % (_deployment_host(), remote)],
                          capture_output=True, text=True,
                          encoding="utf-8", errors="replace", env=env, timeout=timeout)


def _strip_known_hosts_noise(text):
    """ssh 每次都打印的 'Permanently added ... to the list of known hosts' 不是错误。"""
    if not text:
        return ""
    return "\n".join(
        line for line in text.splitlines()
        if "Permanently added" not in line and line.strip()
    )


if __name__ == "__main__":
    args = sys.argv[1:]
    use_sudo = False
    if args and args[0] == "--sudo":
        use_sudo = True
        args = args[1:]
    result = ssh(" ".join(args), sudo=use_sudo)
    if result.stdout:
        print(result.stdout, end="")
    noise = _strip_known_hosts_noise(result.stderr)
    if noise:
        print("[stderr] " + noise)
    print("\n[exit] %d" % result.returncode)
