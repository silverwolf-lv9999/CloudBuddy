#!/usr/bin/env python3
"""沙箱脚本冒烟检查。

这些 python 脚本是作为字符串嵌在 Kotlin 里的，Kotlin 编译器不会检查它们，
单元测试也跑不到（它们只在云端沙箱里执行）。于是出现过这类问题：

  - `set(".git", "node_modules", …)` —— 展开后 set() 收到多个参数，
    运行时 TypeError，tree 工具一调就挂；
  - 命令拼成 `grep … | head`，退出码被换成 head 的 0，失败永远显示成功。

两者都能通过编译和单测。所以这里把脚本从源码里抽出来，用本地 python3
真跑一遍，作为交付前的最后一道闸。

用法：scripts/smoke_agent_scripts.py
没有 python3 时跳过（不视为失败）。
"""

import io
import os
import re
import shutil
import subprocess
import sys
import tempfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
AGENT_DIR = "app/src/full/java/cn/cloudbuddy/app/data/agent"

# 与 ShellTools.SKIP_DIRS 保持一致；不一致时下面会做一次校验
SKIP_DIRS = [".git", "node_modules", "build", "dist", ".gradle", "__pycache__", ".venv", "target"]


def fail(msg):
    print("    [FAIL] " + msg)
    return False


def extract(path, obj_name):
    """从 Kotlin 源码里取出 object 下的 `private val SCRIPT = \"\"\"…\"\"\"`。"""
    text = io.open(path, encoding="utf-8").read()
    i = text.index("object %s" % obj_name)
    j = text.index('private val SCRIPT = """', i)
    start = j + len('private val SCRIPT = """')
    k = text.index('""".trimIndent()', start)
    body = text[start:k]

    lines = body.split("\n")
    while lines and not lines[0].strip():
        lines.pop(0)
    while lines and not lines[-1].strip():
        lines.pop()
    indent = min((len(l) - len(l.lstrip()) for l in lines if l.strip()), default=0)
    return "\n".join(l[indent:] for l in lines) + "\n"


def expand_skip_dirs(body):
    """把 `${SKIP_DIRS.joinToString(...)}` 展开成源码真正会生成的字符串。

    只替换这段表达式，周围的结构（`set([` / `set(`）原样保留——
    否则「set 收到多个参数」这类错法会被检查自己抹平。
    """
    marker = "${SKIP_DIRS"
    while marker in body:
        i = body.index(marker)
        j = body.index("}}", i) + 2
        body = body[:i] + ", ".join('"%s"' % d for d in SKIP_DIRS) + body[j:]
    return body


def check_skip_dirs_in_sync():
    """源码里的 SKIP_DIRS 必须和本脚本里的一致，否则冒烟的结果没有代表性。"""
    text = io.open(os.path.join(ROOT, AGENT_DIR, "ShellTools.kt"), encoding="utf-8").read()
    m = re.search(r'private val SKIP_DIRS = listOf\((.*?)\)', text, re.S)
    if not m:
        return fail("找不到 SKIP_DIRS 定义")
    found = re.findall(r'"([^"]+)"', m.group(1))
    if found != SKIP_DIRS:
        return fail("SKIP_DIRS 与冒烟脚本不一致：源码 %s，脚本 %s" % (found, SKIP_DIRS))
    return True


def prepare(tmp):
    """把 6 个脚本抽到临时目录，tree 的插值就地展开。"""
    scripts = {}
    file_tools = os.path.join(ROOT, AGENT_DIR, "FileTools.kt")
    shell_tools = os.path.join(ROOT, AGENT_DIR, "ShellTools.kt")

    for name in ["ReadFile", "WriteFile", "AppendFile", "EditFile", "MultiEdit"]:
        scripts[name] = extract(file_tools, name)
    tree = extract(shell_tools, "Tree")
    # 只展开 Kotlin 插值，**不动其余结构**。
    # 早先这里是「把 skip 那一整行替换成正确写法」，结果源码里
    # `set(".git", "node_modules", …)` 这种错法被掩盖，检查永远通过。
    tree = expand_skip_dirs(tree)

    for name, body in list(scripts.items()) + [("Tree", tree)]:
        if "${" in body:
            return None, fail("%s 里还有未展开的 Kotlin 插值：%s" % (name, body[body.index("${"):][:40]))
        path = os.path.join(tmp, name + ".py")
        io.open(path, "w", encoding="utf-8").write(body)
        scripts[name] = body
    return scripts, True


def run_script(tmp, name, payload=None, args=()):
    """模拟沙箱的调用形态：payload 走 base64 文件，脚本从 argv[1] 读。"""
    cmd = [sys.executable, os.path.join(tmp, name + ".py")]
    if payload is not None:
        import base64
        pf = os.path.join(tmp, ".payload")
        io.open(pf, "wb").write(base64.b64encode(payload.encode("utf-8")))
        cmd.append(pf)
    cmd.extend(args)
    r = subprocess.run(cmd, capture_output=True, text=True)
    return r.returncode, r.stdout.strip(), r.stderr.strip()


def main():
    print("==> 沙箱脚本冒烟")
    if not shutil.which("python3") and not sys.executable:
        print("    没有 python3，跳过")
        return 0

    ok = check_skip_dirs_in_sync()
    tmp = tempfile.mkdtemp()
    scripts, prepared = prepare(tmp)
    if not prepared:
        return 1
    ok = ok and True

    # ---- read_file ----
    src = os.path.join(tmp, "a.txt")
    io.open(src, "w", encoding="utf-8").write("".join("第 %d 行\n" % i for i in range(1, 11)))
    rc, out, err = run_script(tmp, "ReadFile", args=(src, "1", "1000"))
    ok &= (rc == 0 and "返回第 1-10 行" in out) or fail("read_file 正常读：rc=%d out=%r err=%r" % (rc, out, err))
    # 精确读某一段：offset + lines 必须刚好 5 行，字符预算给足也不该多读。
    # 这是模型猜了三次 maxChars 才凑准的那条路径（第 4 个参数上线前不成立）。
    rc, out, err = run_script(tmp, "ReadFile", args=(src, "3", "200000", "5"))
    ok &= (rc == 0 and "返回第 3-7 行" in out) or fail("read_file lines 精确读取：rc=%d out=%r" % (rc, out))
    # lines 超过剩余行数时应停在末尾，不能报错
    rc, out, err = run_script(tmp, "ReadFile", args=(src, "8", "200000", "50"))
    ok &= (rc == 0 and "返回第 8-10 行" in out) or fail("read_file lines 越界：rc=%d out=%r" % (rc, out))
    rc, out, err = run_script(tmp, "ReadFile", args=(src, "99", "100"))
    ok &= (rc == 0 and "超出文件末尾" in out) or fail("read_file offset 越界：rc=%d out=%r" % (rc, out))
    rc, out, err = run_script(tmp, "ReadFile", args=(os.path.join(tmp, "nope"), "1", "10"))
    ok &= rc != 0 or fail("read_file 不存在的文件必须非 0，实际 %d" % rc)

    # ---- write / append ----
    target = os.path.join(tmp, "sub", "dir", "hello.txt")
    rc, out, err = run_script(tmp, "WriteFile", "第一行\n第二行\n", (target,))
    ok &= (rc == 0 and io.open(target, encoding="utf-8").read() == "第一行\n第二行\n") \
        or fail("write_file 写文件/建父目录：rc=%d out=%r err=%r" % (rc, out, err))
    rc, out, err = run_script(tmp, "AppendFile", "第三行\n", (target,))
    ok &= (rc == 0 and io.open(target, encoding="utf-8").read().endswith("第三行\n")) \
        or fail("append_file：rc=%d out=%r" % (rc, out))

    # ---- edit_file ----
    import json
    rc, out, err = run_script(tmp, "EditFile",
                              json.dumps({"path": target, "old": "第二行", "new": "改过", "all": False}))
    ok &= (rc == 0 and "改过" in io.open(target, encoding="utf-8").read()) or fail("edit_file 唯一替换：rc=%d %r" % (rc, out))
    rc, out, err = run_script(tmp, "EditFile",
                              json.dumps({"path": target, "old": "不存在", "new": "x", "all": False}))
    ok &= rc != 0 or fail("edit_file 找不到 oldText 必须非 0，实际 %d" % rc)
    io.open(target, "w", encoding="utf-8").write("a\na\n")
    rc, out, err = run_script(tmp, "EditFile",
                              json.dumps({"path": target, "old": "a", "new": "z", "all": False}))
    ok &= (rc == 3 and "不唯一" in out) or fail("edit_file 多处匹配应 exit 3，实际 %d %r" % (rc, out))

    # ---- multi_edit：失败必须整批不生效，且提示要说「文件没改」----
    io.open(target, "w", encoding="utf-8").write("L1\nline2\nL3\n")
    rc, out, err = run_script(tmp, "MultiEdit", json.dumps({
        "path": target,
        "edits": [{"oldText": "L1", "newText": "X"}, {"oldText": "不存在", "newText": "Y"}],
    }))
    unchanged = io.open(target, encoding="utf-8").read() == "L1\nline2\nL3\n"
    ok &= (rc != 0 and unchanged and "没改" in out) \
        or fail("multi_edit 失败应不改文件且提示「没改」：rc=%d 未改=%s out=%r" % (rc, unchanged, out))

    # ---- tree ----
    proj = os.path.join(tmp, "proj")
    os.makedirs(os.path.join(proj, "src"))
    os.makedirs(os.path.join(proj, "node_modules", "x"))
    os.makedirs(os.path.join(proj, ".git"))
    io.open(os.path.join(proj, "src", "A.kt"), "w").write("x")
    io.open(os.path.join(proj, "README.md"), "w").write("x")
    # 注意：tree 没有 payload，argv[1] 是路径
    r = subprocess.run([sys.executable, os.path.join(tmp, "Tree.py"), proj, "2"],
                       capture_output=True, text=True)
    ok &= (r.returncode == 0 and "README.md" in r.stdout and "node_modules" not in r.stdout
           and not r.stderr.strip()) \
        or fail("tree：rc=%d stderr=%r out=%r" % (r.returncode, r.stderr.strip(), r.stdout))

    if ok:
        print("    6 个脚本冒烟通过（read_file / write_file / append_file / edit_file / multi_edit / tree）")
        return 0
    return 1


if __name__ == "__main__":
    sys.exit(main())
