# -*- coding: utf-8 -*-
"""
在本机 git push 会卡住时用的推送脚本（沿用股票筛选2 的做法）。

背景：这台机器上 `git push` / `git credential fill` 会走进一个交互式凭据选择器
（system 级 credential.helper = helper-selector），终端里没有交互界面时会一直挂着。
本脚本从 GCM 直接取 token，用 `-c credential.helper=` 清空助手列表后再推，
token 只在内存里，不落盘、不打印。同时清掉环境变量里的代理并绕过 github 专属代理。

用法：
    python tools/push_with_token.py                  # 推当前分支
    python tools/push_with_token.py v4-firstboard-bigyang-yin
"""

import os
import subprocess
import sys

OWNER, REPO = "zzxtx", "stock-screener"
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def _gcm_exe():
    """找出全局配置里的 GCM 可执行文件路径。"""
    try:
        out = subprocess.run(["git", "config", "--global", "--get",
                              "credential.helper"],
                             capture_output=True, text=True, encoding="utf-8",
                             timeout=15)
    except Exception:            # noqa: BLE001
        return ""
    v = out.stdout.strip()
    if v.startswith("!"):
        v = v[1:].strip()
    v = v.strip('"')
    return v if v and os.path.exists(v) else ""


def get_token():
    """从 git 凭据助手取 token。只在内存里用，不落盘、不打印。"""
    payload = "protocol=https\nhost=github.com\n\n"

    gcm = _gcm_exe()
    if gcm:
        try:
            out = subprocess.run([gcm, "get"], input=payload,
                                 capture_output=True, text=True,
                                 encoding="utf-8", timeout=30)
            for line in out.stdout.splitlines():
                if line.startswith("password="):
                    return line[len("password="):].strip()
        except Exception:        # noqa: BLE001
            pass

    try:                          # 兜底，必须带超时，否则可能永久挂住
        out = subprocess.run(["git", "credential", "fill"], input=payload,
                             capture_output=True, text=True,
                             encoding="utf-8", timeout=30)
    except Exception:            # noqa: BLE001
        return ""
    for line in out.stdout.splitlines():
        if line.startswith("password="):
            return line[len("password="):].strip()
    return ""


def main():
    if len(sys.argv) > 1:
        branch = sys.argv[1]
    else:
        branch = subprocess.run(["git", "rev-parse", "--abbrev-ref", "HEAD"],
                                capture_output=True, text=True,
                                encoding="utf-8", cwd=ROOT).stdout.strip()

    tok = get_token()
    if not tok:
        print("拿不到 GitHub 凭据")
        return 1

    url = "https://zzxtx:%s@github.com/%s/%s.git" % (tok, OWNER, REPO)
    cmd = ["git", "-c", "credential.helper=", "-c", "http.https://github.com.proxy=",
           "push", url, "refs/heads/%s" % branch]

    env = dict(os.environ)
    for k in ("HTTP_PROXY", "HTTPS_PROXY", "http_proxy", "https_proxy"):
        env.pop(k, None)
    env["GIT_TERMINAL_PROMPT"] = "0"

    try:
        r = subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8",
                           timeout=150, env=env, cwd=ROOT)
    except subprocess.TimeoutExpired:
        print("超时：150 秒未完成")
        return 2

    out = (r.stdout + r.stderr).replace(tok, "***")
    print(out.strip())
    return 0 if r.returncode == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
