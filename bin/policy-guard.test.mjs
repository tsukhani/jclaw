// node --test bin/policy-guard.test.mjs
// The command layer is driven with a stubbed git state; the ref layer runs the real .githooks/pre-push against local
// bare remotes, so /deploy's and /renovate's pushes are shown passing through git itself.

import { deepStrictEqual, strictEqual } from "node:assert";
import { spawn, spawnSync } from "node:child_process";
import { chmodSync, copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, writeFileSync }
  from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { REASONS, commandVerdict, hookVerdict, refsVerdict } from "./policy-guard.mjs";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const GUARD = join(ROOT, "bin", "policy-guard.mjs");

const RELEASE = { branch: "main", subject: "Release v0.19.79", mainCheckout: true, onMain: true, releaseOverMain: true,
  version: "0.19.79" };
const SHA = "c".repeat(40);
const ARGV = "/usr/bin/java -cp /repo/precompiled:/Users/x/.gradle/caches/a.jar play.server.Server";
const ctx = (state = RELEASE, pid = "4242", argv = ARGV, daemons = []) => ({
  cwd: "/repo",
  forkDir: "/opt/play1",
  state: () => state,
  serverPid: () => pid,
  serverArgv: () => argv,
  gradleDaemons: () => daemons,
});
// A Gradle 9.9.4 daemon's command line as this repository's gradle.properties starts one.
const DAEMON = "/usr/bin/java -Xmx2g -XX:MaxMetaspaceSize=512m --add-opens=java.base/java.util=ALL-UNNAMED "
  + "-Dfile.encoding=UTF-8 -javaagent:/opt/x/.gradle/wrapper/dists/gradle-9.9.4-bin/x/gradle-9.9.4/lib/agents/"
  + "gradle-instrumentation-agent-9.9.4.jar -cp /opt/x/.gradle/wrapper/dists/gradle-9.9.4-bin/x/gradle-9.9.4/lib/"
  + "gradle-daemon-main-9.9.4.jar org.gradle.launcher.daemon.bootstrap.GradleDaemon 9.9.4";
const refused = (rule) => ({ rule, reason: REASONS[rule] });

// The renovate cleanup as .claude/commands/renovate.md step 12 runs it.
const RENOVATE_CLEANUP = `/usr/bin/git fetch -q origin --prune
/usr/bin/git branch -r --list 'origin/renovate/*' | sed 's|^ *origin/||' |
  while read -r b; do /usr/bin/git merge-base --is-ancestor "origin/$b" HEAD && echo "$b"; done |
  xargs -r /usr/bin/git push origin --delete`;

// The candidate cleanup exactly as .claude/commands/deploy.md step 7 runs it, with the release commit's sha filled in.
const CANDIDATE_CLEANUP = `/usr/bin/git branch -r --list 'origin/candidate/*' | sed 's|^ *origin/||' |
  while read -r b; do /usr/bin/git merge-base --is-ancestor "origin/$b^" "${"c".repeat(40)}" && echo "$b"; done |
  xargs -r /usr/bin/git push origin --delete`;

const CASES = [
  // /deploy's own pushes
  ["/usr/bin/git push origin HEAD", null],
  ["/usr/bin/git push github HEAD", null],
  [`/usr/bin/git push origin ${SHA}:refs/heads/main`, null],
  [`/usr/bin/git push github ${SHA}:refs/heads/main`, null],
  ['/usr/bin/git push origin "refs/tags/v0.19.79"', null],
  ['/usr/bin/git push github "refs/tags/v0.19.79"', null],
  [RENOVATE_CLEANUP, null],
  ["git push origin --delete renovate/pnpm-11.x", null],
  // /release-check's candidate and its cleanup
  [CANDIDATE_CLEANUP, null],
  [`/usr/bin/git push origin ${SHA}:refs/heads/candidate/v0.19.79-rc.1`, null],
  ["/usr/bin/git push origin --delete candidate/v0.19.79-rc.1", null],
  [`/usr/bin/git push origin --delete candidate/${SHA.slice(0, 12)}`, null],
  [`git push github ${SHA}:refs/heads/candidate/v0.19.79-rc.1`, "push"],
  [`git push origin ${SHA}:refs/heads/candidate/${SHA.slice(0, 12)}`, "push"],
  [`git push origin ${SHA}:refs/heads/candidate/deadbeef`, "push"],
  ["git push origin HEAD:refs/heads/candidate/v0.19.79-rc.1", "push"],
  [`git push --force origin ${SHA}:refs/heads/candidate/v0.19.79-rc.1`, "push"],
  ["git push origin --delete candidate/feature", "push"],
  // bin/main-build.mjs pushes main for Jenkins once it has scanned it for credentials, so no one types that push.
  [`git push origin ${SHA}:refs/heads/main-build/${SHA}`, "push"],
  ["node bin/main-build.mjs wait", null],
  ["git push github --delete candidate/v0.19.79-rc.1", "push"],
  // other pushes
  ["git push", "push"],
  ["git push origin main", "push"],
  ["git push upstream HEAD", "push"],
  ["git push --force origin HEAD", "push"],
  ["git push origin HEAD --dry-run", "push"],
  ["git push origin refs/tags/v0.19.79-rc1", "push"],
  ["git push origin --tags", "push"],
  ["git push origin --delete main", "push"],
  ["git push github --delete renovate/pnpm-11.x", "push"],
  ["rtk git push origin main", "push"],
  ["env FOO=1 git push origin main", "push"],
  ['bash -c "git push origin main"', "push"],
  ["sh -lc 'cd /repo && git push'", "push"],
  ['echo "$(git push origin main)"', "push"],
  ["echo `git push`", "push"],
  ["eval git push origin main", "push"],
  ["git status && git push", "push"],
  ["for r in origin github; do git push $r main; done", "push"],
  // text that only mentions a push
  ["echo git push", null],
  ["git log --grep push", null],
  ["grep -n 'git push' .claude/commands/deploy.md", null],
  ["cat <<'EOF'\ngit push --force\nEOF", null],
  // hook skipping
  ["git commit --no-verify -m x", "noVerify"],
  ["git commit -nm x", "noVerify"],
  ["git commit -an -m x", "noVerify"],
  ["git commit -m -n", null],
  ["git commit -mn", null],
  ['git commit -m "never use --no-verify"', null],
  ["git commit -F - <<'EOF'\nfix: never --no-verify\nEOF", null],
  ["git commit -F - <<'EOF'\nmsg\nEOF\ngit push", "push"],
  ["git push origin HEAD --no-verify", "noVerify"],
  ["git merge --no-verify feature", "noVerify"],
  ["git merge -n feature", null],
  ["git rebase --no-verify main", "noVerify"],
  // git takes a long option's unique prefix as the option, and refuses an ambiguous one (git 2.54)
  ["git commit --no-verif -m x", "noVerify"],
  ["git commit --no-veri -m x", "noVerify"],
  ["git commit --no-ver -m x", "noVerify"],
  ["git push origin HEAD --no-verif", "noVerify"],
  ["git merge --no-verif feature", "noVerify"],
  ["git commit --no-edit -m x", null],
  ["git commit --no-verbose -m x", null],
  ["git merge --no-verify-signatures feature", null],
  ["git -c core.hooksPath=/dev/null commit -m x", "hooksPath"],
  ["GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=core.hooksPath GIT_CONFIG_VALUE_0=/dev/null git commit -m x", "hooksPath"],
  ["git config core.hooksPath .githooks", null],
  ["git config core.hooksPath", null],
  ["git config --get core.hooksPath", null],
  ["git config core.hooksPath /dev/null", "hooksPath"],
  ["git config --unset core.hooksPath", "hooksPath"],
  ["JCLAW_SKIP_TESTS=1 git push origin HEAD", "skipTests"],
  ["export JCLAW_SKIP_TESTS=1", "skipTests"],
  ["grep JCLAW_SKIP_TESTS .githooks/pre-push", null],
  // stash
  ["git stash", null],
  ["git stash pop", null],
  ["git stash show -u", null],
  ['git stash push -m "-u"', null],
  ["git stash -u", "stash"],
  ["git stash -ku", "stash"],
  ["git stash -a", "stash"],
  ["git stash push --include-untracked -m wip", "stash"],
  ["git stash save -u wip", "stash"],
  ["git stash push --include-untr -m wip", "stash"],
  ["git stash push --inc", "stash"],
  ["git stash --al", "stash"],
  ["git stash push --index", null],
  ["git stash push --keep-index -m wip", null],
  ["git stash push --no-include-untracked", null],
  // the play1 fork is a fork session's to change
  ["git -C /opt/play1 commit -m x", "fork"],
  ["git -C /opt/play1 add framework/src/play/Play.java", "fork"],
  ["git -C /opt/play1 checkout main", "fork"],
  ["git -C /opt/play1 reset --hard HEAD~1", "fork"],
  ["git -C /opt/play1 merge feature", "fork"],
  ["git -C /opt/play1 rebase main", "fork"],
  ["git -C /opt/play1 tag v1.13.99", "fork"],
  ["git -C /opt/play1 push origin HEAD", "fork"],
  ["git -C /opt/play1 stash", "fork"],
  ["git -C /opt/play1 worktree add .claude/worktrees/x", "fork"],
  ["/usr/bin/git -C /opt/play1 cherry-pick abc1234", "fork"],
  ["cd /opt/play1 && git commit -m x", "fork"],
  ["cd /opt/play1/framework && git add src", "fork"],
  ["git -C /opt/play1 log --oneline -5", null],
  ["git -C /opt/play1 show HEAD", null],
  ["git -C /opt/play1 diff", null],
  ["git -C /opt/play1 status", null],
  ["git -C /opt/play1 worktree list", null],
  ["git -C /opt/play1 worktree list --porcelain", null],
  // tags, stashes and ignored files read through commands that never write
  ["git -C /opt/play1 for-each-ref refs/tags --format=%(refname:short)", null],
  ["git -C /opt/play1 log -g --oneline refs/stash", null],
  ["git -C /opt/play1 status --ignored --short", null],
  ["git -C /opt/play1 stash list", "fork"],
  ["git -C /opt/play1 stash show -p stash@{0}", "fork"],
  ["git -C /opt/play1 tag", "fork"],
  ["git -C /opt/play1 tag -l 'v1.13.*'", "fork"],
  ["git -C /opt/play1 tag --list --sort=-v:refname", "fork"],
  ["git -C /opt/play1 tag --contains HEAD", "fork"],
  ["git -C /opt/play1 tag -v v1.13.138", "fork"],
  ["git -C /opt/play1 clean -n", "fork"],
  ["git -C /opt/play1 clean --dry-run -d", "fork"],
  ["git -C /opt/play1 worktree remove .claude/worktrees/x", "fork"],
  ["git -C /opt/play1 worktree prune", "fork"],
  ["git -C /opt/play1 stash pop", "fork"],
  ["git -C /opt/play1 stash drop", "fork"],
  ["git -C /opt/play1 tag -d v1.13.99", "fork"],
  ["git -C /opt/play1 tag -a v1.13.99 -m x", "fork"],
  ["git -C /opt/play1 clean -fd", "fork"],
  // a value-taking option swallows the next word, so a read flag there is a value (found by review, git 2.54)
  ["git -C /opt/play1 clean -f -e -n", "fork"],
  ["git -C /opt/play1 clean -fen", "fork"],
  ["git -C /opt/play1 clean --exclude -n -f", "fork"],
  ["git -C /opt/play1 clean -fn", "fork"],
  ["git -C /opt/play1 tag -m -l v2", "fork"],
  ["git -C /opt/play1 tag -l -a v2 -m x", "fork"],
  ["git -C /opt/play1 tag --list -F notes.txt v2", "fork"],
  ["git -C /opt/play1 tag -v -f v2", "fork"],
  ["git -C /opt/play1 stash show -p --output=/opt/play1/x.patch", "fork"],
  ["git -C /opt/play1 stash show -p --output /tmp/x.patch", "fork"],
  ["git -C /opt/play1 stash list --output=/opt/play1/x", "fork"],
  // git takes a long option's unique prefix, so an option not fully recognised makes the form a write (git 2.54)
  ["git -C /opt/play1 clean -f --exclud -n", "fork"],
  ["git -C /opt/play1 clean -n --force", "fork"],
  ["git -C /opt/play1 tag --mess -l v2", "fork"],
  ["git -C /opt/play1 tag -l --anno v2", "fork"],
  ["git -C /opt/play1 tag --del v1.13.99", "fork"],
  ["git -C /opt/play1 tag -l -x v2", "fork"],
  ["git -C /opt/play1 tag v2", "fork"],
  ["git -C /opt/play1 stash show -p --outp=/opt/play1/x", "fork"],
  ["git -C /opt/play1 stash show --outpu /tmp/x", "fork"],
  ["git -C /opt/play1 tag -l --sort=-v:refname --format=%(refname:short)", "fork"],
  ["git -C /opt/play1 tag -n5 -l 'v1.*'", "fork"],
  ["git -C /opt/play1 clean --dry-run --exclude=build -d", "fork"],
  // --format and --sort take the next word and do not list; the listing options take it and still list (git 2.54)
  ["git -C /opt/play1 tag --format -l v2", "fork"],
  ["git -C /opt/play1 tag --sort -l v2", "fork"],
  ["git -C /opt/play1 tag --sort=refname v2", "fork"],
  ["git -C /opt/play1 tag --format=%(refname) v2", "fork"],
  ["git -C /opt/play1 tag --contains HEAD v2", "fork"],
  ["git -C /opt/play1 tag --points-at HEAD", "fork"],
  ["git -C /opt/play1 tag --merged HEAD -l 'v1.*'", "fork"],
  ["cd /opt/play1 && git log -1 --format=%s", null],
  ["cat /opt/play1/framework/src/play/version", null],
  ["grep -rn PlayTestSession /opt/play1/framework/src", null],
  ["git -C /opt/play1-old commit -m x", null],
  // from the shell, the fork takes only reads (JF-1382, the operator's choice to fail closed)
  ["sed -i '' 's/1.13/1.14/' /opt/play1/build.xml", "fork"],
  ["cp lib/h2.jar /opt/play1/framework/lib/", "fork"],
  ["mv /opt/play1/framework/a.jar /opt/play1/framework/b.jar", "fork"],
  ["rm -rf /opt/play1/tmp", "fork"],
  ["touch /opt/play1/framework/x", "fork"],
  ["echo x > /opt/play1/framework/x.txt", "fork"],
  ["echo x >> /opt/play1/notes.md", "fork"],
  ["printf x | tee /opt/play1/x", "fork"],
  ["cd /opt/play1 && ant jar", "fork"],
  ["cd /opt/play1/framework && echo x > x.txt", "fork"],
  ["(cd /opt/play1 && rm build.xml)", "fork"],
  ["pushd /opt/play1 && rm build.xml", "fork"],
  ["env -C /opt/play1 rm build.xml", "fork"],
  ["find /opt/play1 -name '*.class' -delete", "fork"],
  ["find /opt/play1 -name x -exec rm {} \\;", "fork"],
  ["ls /opt/play1/*.tmp | xargs rm", "fork"],
  ["P=/opt/play1; rm -rf $P/tmp", "fork"],
  ["tar -C /opt/play1 -xf fork.tar", "fork"],
  ["dd if=x of=/opt/play1/x", "fork"],
  ["unzip build.zip -d /opt/play1/framework", "fork"],
  ["rg --pre rm x /opt/play1", "fork"],
  ["rm -rf /opt", "fork"],
  ["rm -rf /opt/pla*", "fork"],
  [`python3 -c "open('/opt/play1/x', 'w').write('')"`, "fork"],
  ["python3 - <<'EOF'\nopen('/opt/play1/x', 'w').write('')\nEOF", "fork"],
  [`python3 <<< "open('/opt/play1/x', 'w')"`, "fork"],
  ["sh -c 'echo x > /opt/play1/x'", "fork"],
  ["git -C /opt/play1 branch -D feature", "fork"],
  ["git -C /opt/play1 fetch origin", "fork"],
  ["git -C /opt/play1 update-ref refs/heads/x HEAD", "fork"],
  ["git -C /opt/play1 config user.name x", "fork"],
  ["git -C /opt/play1 -c core.pager=cat log", "fork"],
  ["git -C /opt/play1 log -p --output=/tmp/x.patch", "fork"],
  ["GIT_DIR=/opt/play1/.git git checkout main", "fork"],
  ["git --git-dir=/opt/play1/.git --work-tree=/opt/play1 checkout main", "fork"],
  ['git -C "$FORK" commit -m x; ls /opt/play1', "fork"],
  // the security review's bypasses of the first cut: env -S, a brace or root glob, a program read from stdin, cd --,
  // CDPATH and pushd's stack, and git configuration set through the environment
  [`env -S "rm /opt/play1/build.xml"`, "fork"],
  ["env -S'rm /opt/play1/build.xml'", "fork"],
  [`env --split-string="rm /opt/play1/build.xml"`, "fork"],
  ["env -C /opt/play1 -S 'rm build.xml'", "fork"],
  ["rm -rf /opt/play{1,}", "fork"],
  ["rm -rf /*", "fork"],
  [`echo "open('/opt/play1/x', 'w')" | python3`, "fork"],
  ["ls /opt/play1 && cat w.py | python3 -", "fork"],
  ["ls /opt/play1 && sh < w.sh", "fork"],
  ["cd -- /opt/play1 && rm build.xml", "fork"],
  ["CDPATH=/opt; cd play1 && rm build.xml", "fork"],
  ["ls /opt/play1; pushd +1 && rm build.xml", "fork"],
  ["GIT_EXTERNAL_DIFF=./x.sh git -C /opt/play1 diff", "fork"],
  [`GIT_CONFIG_PARAMETERS="'core.pager=x'" git -C /opt/play1 log`, "fork"],
  ["export GIT_EXTERNAL_DIFF=./x.sh; git -C /opt/play1 diff", "fork"],
  ["git -C /opt/play1 -ccore.pager=x log", "fork"],
  ["git -C /opt/play1 --config-env=core.pager=P log", "fork"],
  ["GIT_TRACE=/opt/play1/trace.txt git -C /opt/play1 status", "fork"],
  ["git -C /opt/play1 diff HEAD~1", null],
  ["ls /*", null],
  ["python3 bin/x.py", null],
  ["cd -- docs && rm x.md", null],
  ["GIT_EXTERNAL_DIFF=./x.sh git diff", null],
  // the second review's forms an honest mistake can take: a versioned interpreter, the program given as the file of
  // its input, and a bare pushd, which swaps to the directory under the top of its stack
  ["ls /opt/play1 && cat w.py | python3.12", "fork"],
  ["ls /opt/play1 && /opt/homebrew/bin/perl5.34 < w.pl", "fork"],
  ["cat /opt/play1/x.py | python3 /dev/stdin", "fork"],
  ["ls /opt/play1 && python3 /dev/fd/0 < w.py", "fork"],
  ["pushd /opt/play1; pushd /tmp; pushd; rm build.xml", "fork"],
  ["python3.12 bin/x.py", null],
  ["python3 /dev/stdin <<'EOF'\nprint(1)\nEOF", null],
  ["head /opt/play1/build.xml | python3 bin/count.py", null],
  ["pushd docs && pushd && rm x.md", null],
  // a JClaw file whose text names the fork is the Edit tool's: the shell cannot tell that text from a path it writes
  ["sed -i '' 's|/opt/play1|/opt/fork|' AGENTS.md", "fork"],
  ["head -20 /opt/play1/build.xml", null],
  ["tail -n 5 /opt/play1/framework/src/play/version", null],
  ["ls -la /opt/play1/framework/lib | grep h2", null],
  ["wc -l /opt/play1/build.xml", null],
  ["find /opt/play1/framework/lib -name '*.jar' | sort", null],
  ["rg -n Invoker /opt/play1/framework/src", null],
  ["unzip -l /opt/play1/framework/lib/play.jar", null],
  ["unzip -p /opt/play1/framework/play.jar META-INF/MANIFEST.MF | head", null],
  ["jar tf /opt/play1/framework/play.jar", null],
  ["javap -cp /opt/play1/framework/play.jar play.Play", null],
  ["diff /opt/play1/build.xml build.xml", null],
  ["cd /opt/play1 && ls && git log -1 --oneline", null],
  ["grep -rn Invoker /opt/play1/framework/src > /tmp/hits.txt 2>/dev/null", null],
  ["find /opt/play1 -name '*.jar' | xargs -n1 unzip -l", null],
  ["F=/opt/play1/framework; ls $F/lib", null],
  ["git -C /opt/play1 rev-parse HEAD", null],
  ["git -C /opt/play1 ls-files | wc -l", null],
  ["git --git-dir=/opt/play1/.git log -1", null],
  // JClaw commands that only mention the fork
  ['git commit -m "fix: the guard refuses shell writes under /opt/play1"', null],
  ["git commit -F - <<'EOF'\nfix: shell writes under /opt/play1\nEOF", null],
  ['grep -rn "/opt/play1" docs/agents', null],
  ["cat > /tmp/notes.md <<'EOF'\nThe fork lives at /opt/play1.\nEOF", null],
  ["echo '/opt/play1' >> /tmp/x.txt", null],
  ["rm -rf /opt/play1-old/tmp", null],
  ["tr / _ < x.txt", null],
  ["awk -F/ '{print $1}' x.txt", null],
  // stopping the instance
  ["./jclaw.sh status", null],
  ["./jclaw.sh test", null],
  ["./jclaw.sh backup", null],
  ["cat jclaw.sh | grep restart", null],
  ["./jclaw.sh restart", "stop"],
  ["./jclaw.sh --dev restart", "stop"],
  ["bash jclaw.sh stop", "stop"],
  ["/Users/someone/jclaw/jclaw.sh compact", "stop"],
  ["JCLAW_OPERATOR_APPROVED=1 ./jclaw.sh restart", null],
  ["env JCLAW_OPERATOR_APPROVED=1 ./jclaw.sh restart", null],
  ["JCLAW_OPERATOR_APPROVED=0 ./jclaw.sh restart", "stop"],
  ["kill 4242", "stop"],
  ["kill -9 4242", "stop"],
  ["kill $(cat server.pid)", "stop"],
  ["lsof -ti :9000 | xargs kill", "stop"],
  ["kill 5555", null],
  ["kill -0 4242", null],
  ["JCLAW_OPERATOR_APPROVED=1 kill 4242", null],
  ["pkill java", "stop"],
  ["pkill -9 jav", "stop"],
  ["pkill -i JAVA", "stop"],
  ["killall java", "stop"],
  ["pkill -f play.server.Server", "stopMatch"],
  ["pkill -f gradle", "stopMatch"],
  ["killall -m 'ja.*'", "stop"],
  ["pkill -F server.pid", "stop"],
  ["pkill -f :9000", "stop"],
  ["pkill -f '('", "stop"],
  ["jclaw restart", "stop"],
  ["~/.local/bin/jclaw --dev stop", "stop"],
  ["bash ~/.local/bin/jclaw stop", "stop"],
  ["pkill -f vitest", null],
  ["pkill node", null],
  ["pkill -x jav", null],
  ["killall node", null],
  ["JCLAW_OPERATOR_APPROVED=1 pkill java", null],
  ["JCLAW_OPERATOR_APPROVED=1 killall java", null],
  ["jclaw status", null],
  ["JCLAW_OPERATOR_APPROVED=1 jclaw restart", null],
  ["ls ~/.jclaw/jclaw", null],
  ["pgrep -f play.server.Server", null],
  // pkill and killall options
  ["pkill -KILL java", "stop"],
  ["pkill -SIGKILL node", null],
  ["pkill -fi PLAY.SERVER", "stopMatch"],
  ["pkill -Fserver.pid", "stop"],
  ["pkill -F other.pid", null],
  ["pkill -u java node", null],
  ["pkill -u 501", "stop"],
  ["pkill node java", "stop"],
  ["pkill -v node", "stop"],
  ["pkill -v java", null],
  ["pkill -fv java", null],
  ["pkill -fvx java", "stopMatch"],
  ["killall -9 java", "stop"],
  ["killall -m node", null],
  ["killall -m '('", "stop"],
  ["killall jav", null],
  ["killall -u java node", null],
  ["killall -c java", "stop"],
  ["killall -s java", null],
  ["echo server.pid | xargs pkill -F", "stop"],
  ["pkill -Fother.pid java", "stop"],
  ["pkill -ujava node", null],
  ["pkill -P 1", "stop"],
  ["pkill -G 20", "stop"],
  ["pkill -g 0", "stop"],
  ["pkill -t ttys001", "stop"],
  ["pkill -f -io PLAY.SERVER.SERVER", "stopMatch"],
  ["pkill -io JAVA", null],
  ["pkill --full play.server.Server", "stopMatch"],
  ["pkill --ignore-case JAVA", "stop"],
  ["pkill --exact jav", null],
  ["pkill --inverse node", "stop"],
  ["pkill -0 java", null],
  ["killall -0 java", null],
  ["killall -vu alice", "stop"],
  ["killall -vualice", "stop"],
  ["killall -u 501", "stop"],
  ["killall -t ttys001", "stop"],
  ["killall -d java", null],
  // patterns the guard cannot read as pkill does
  ["pkill '[[:alpha:]]ava'", "stop"],
  ["killall -m '[[:alpha:]]ava'", "stop"],
  ["killall '[[:alpha:]]ava'", null],
  ["pkill -f 'vitest[.]js'", null],
  ['pkill "$NAME"', "stop"],
  ['pkill -f "$(cat f)"', "stop"],
  ['killall "${NAME}"', "stop"],
  ["pkill -f 'vitest$'", null],
  ["jclaw.cmd restart", "stop"],
  ["jclaw.cmd status", null],
  // gradle --stop stops every daemon on the host (JF-1534), here as the review subagent of 2026-12-26 ran it
  ["(cd .claude/worktrees/tmp-review && ./gradlew --stop >/dev/null 2>&1; true)", "gradleStop"],
  ["./gradlew --stop", "gradleStop"],
  ["gradle --stop", "gradleStop"],
  ["./gradlew -q --stop", "gradleStop"],
  ["sh ./gradlew --stop", "gradleStop"],
  ["bash -c './gradlew --stop'", "gradleStop"],
  ["rtk ./gradlew --stop", "gradleStop"],
  ["gradlew.bat --stop", "gradleStop"],
  ["sh -x ./gradlew --stop", "gradleStop"],
  ["bash -e -o pipefail ./gradlew --stop", "gradleStop"],
  ["printf -- '--stop' | xargs ./gradlew", "gradleStop"],
  ["java -cp gradle/wrapper/gradle-wrapper.jar org.gradle.wrapper.GradleWrapperMain --stop", "gradleStop"],
  ["java -jar gradle/wrapper/gradle-wrapper.jar --stop", "gradleStop"],
  ["./gradlew $(echo --stop)", "gradleStop"],
  ["OPT=--stop; ./gradlew $OPT", "gradleStop"],
  ["printf -- --stop | xargs sh -c './gradlew \"$@\"' _", "gradleStop"],
  ["bash --rcfile /dev/null ./gradlew --stop", "gradleStop"],
  ["sh -euo pipefail ./gradlew --stop", "gradleStop"],
  ["bash -eo pipefail ./jclaw.sh restart", "stop"],
  ["bash --init-file x ./jclaw.sh restart", "stop"],
  ['./gradlew "--st"op', "gradleStop"],
  ["./gradlew --sto''p", "gradleStop"],
  ["echo './gradlew --stop' | sh", "gradleStop"],
  ["bash <<< './gradlew --stop'", "gradleStop"],
  ["printf './gradlew test' | bash", null],
  ["pkill -f GradleDaemon", null],
  ["bash -x ./jclaw.sh restart", "stop"],
  ["bash -x ./gradlew test --rerun", null],
  ["git ls-files | xargs ./gradlew spotlessApply", null],
  ["java -jar gradle/wrapper/gradle-wrapper.jar test", null],
  ["pkill -f 'Gradle Test Executor'", null],
  ["pgrep -fl GradleDaemon", null],
  ["./gradlew test --rerun --tests RestartProgressScriptTest", null],
  ["./gradlew --status", null],
  ["./gradlew --no-daemon playPrecompile", null],
  ['/usr/bin/git commit -m "never run ./gradlew --stop"', null],
  ["/usr/bin/git grep -n -e '--stop' -- jclaw.sh", null],
  ["grep -rn -- '--stop' jclaw.sh", null],
  ["echo ./gradlew --stop", null],
];

for (const [command, rule] of CASES) {
  test(`${rule ?? "allowed"}: ${command.replace(/\n/g, "⏎")}`, () => {
    deepStrictEqual(commandVerdict(command, ctx()), rule ? refused(rule) : null);
  });
}

// With a Gradle daemon running: a kill that reaches it is refused, the operator's approval to stop JClaw included.
const DAEMON_CASES = [
  ["pkill -f GradleDaemon", "gradleStop"],
  ["pkill -f 'org.gradle.launcher.daemon'", "gradleStop"],
  ["pkill -f Xmx2g", "gradleStop"],
  ["pkill GradleDaemon -f", "gradleStop"],
  ["kill $(pgrep -f GradleDaemon)", "gradleStop"],
  ["kill $(pgrep -d ' ' -f GradleDaemon)", "gradleStop"],
  ["pgrep -f GradleDaemon | xargs kill", "gradleStop"],
  ['P=GradleDaemon; JCLAW_OPERATOR_APPROVED=1 pkill -f "$P"', "gradleStop"],
  ["JCLAW_OPERATOR_APPROVED=1 pkill -f '[[:alpha:]]radleDaemon'", "gradleStop"],
  ["JCLAW_OPERATOR_APPROVED=1 pkill -f gradle", "gradleStop"],
  ["JCLAW_OPERATOR_APPROVED=1 pkill java", "gradleStop"],
  ["JCLAW_OPERATOR_APPROVED=1 killall java", "gradleStop"],
  ["JCLAW_OPERATOR_APPROVED=1 killall -r jav.", "gradleStop"],
  ["kill 5151", "gradleStop"],
  ["kill -9 5151", "gradleStop"],
  ["JCLAW_OPERATOR_APPROVED=1 kill 5151", "gradleStop"],
  ["kill -0 5151", null],
  ["kill 6161", null],
  ["ps aux | grep GradleDaemon | awk '{print $2}' | xargs kill", "gradleStop"],
  ["kill $(ps ax | grep GradleDaemon | awk '{print $1}')", "gradleStop"],
  ["kill $(jps -q)", "gradleStop"],
  ["pgrep -f vitest | xargs kill", null],
  ["kill $(pidof java)", "gradleStop"],
  ["kill $(jcmd -l | awk '/Daemon/{print $1}')", "gradleStop"],
  ["kill $(lsof -ti :3000)", null],
  ["pkill -f Xmx512m", null],
  ["pkill -f 'Gradle Test Executor'", null],
  ["pkill -f vitest", null],
  ["pgrep -fl GradleDaemon", null],
  ["JCLAW_OPERATOR_APPROVED=1 kill 4242", null],
  ["kill 4242", "stop"],
];

for (const [command, rule] of DAEMON_CASES) {
  test(`with a daemon, ${rule ?? "allowed"}: ${command}`, () => {
    deepStrictEqual(commandVerdict(command, ctx(RELEASE, "4242", ARGV, [{ pid: "5151", argv: DAEMON }])),
      rule ? refused(rule) : null);
  });
}

test("a push of HEAD needs the exact release subject", () => {
  for (const subject of ["Release v0.19.79 hotfix", "release v0.19.79", "Release 0.19.79", "fix(deploy): x"]) {
    deepStrictEqual(commandVerdict("git push origin HEAD", ctx({ ...RELEASE, subject })), refused("push"), subject);
  }
});

test("a version tag passes only on the release commit of its own version, on main", () => {
  const seen = [];
  const tagged = (over) => ({ ...ctx(), state: (_dir, rev) => { seen.push(rev); return { ...RELEASE, ...over }; } });
  for (const remote of ["origin", "github"]) {
    deepStrictEqual(commandVerdict(`/usr/bin/git push ${remote} "refs/tags/v0.19.79"`, tagged({})), null, remote);
  }
  deepStrictEqual(seen, ["refs/tags/v0.19.79^{commit}", "refs/tags/v0.19.79^{commit}"]);
  for (const subject of ["feat: unreleased work", "Release v0.19.80", "Release v0.19.79 hotfix"]) {
    deepStrictEqual(commandVerdict("git push github refs/tags/v0.19.79", tagged({ subject })), refused("push"), subject);
  }
  deepStrictEqual(commandVerdict("git push github refs/tags/v0.19.79", tagged({ onMain: false })), refused("push"));
});

test("a release commit pushed by name must be a release, on main, named in full", () => {
  const command = `git push github ${SHA}:refs/heads/main`;
  deepStrictEqual(commandVerdict(command, ctx({ ...RELEASE, subject: "feat: a peer's work" })), refused("push"));
  deepStrictEqual(commandVerdict(command, ctx({ ...RELEASE, onMain: false })), refused("push"));
  deepStrictEqual(commandVerdict(command, ctx({ ...RELEASE, branch: "release" })), refused("push"));
  deepStrictEqual(commandVerdict(command, ctx({ ...RELEASE, mainCheckout: false })), refused("push"));
  deepStrictEqual(commandVerdict("git push github cccccccc:refs/heads/main", ctx()), refused("push"));
  deepStrictEqual(commandVerdict(`git push github ${SHA}:refs/heads/other`, ctx()), refused("push"));
  deepStrictEqual(commandVerdict(`git push --force github ${SHA}:refs/heads/main`, ctx()), refused("push"));
});

test("a candidate is pushed only from main in the main checkout, and only a release commit made over main", () => {
  const command = `git push origin ${SHA}:refs/heads/candidate/v0.19.79-rc.1`;
  const releaseCommit = { ...RELEASE, onMain: false };
  deepStrictEqual(commandVerdict(command, ctx(releaseCommit)), null);
  deepStrictEqual(commandVerdict(`git push origin ${SHA}:refs/heads/candidate/v0.19.79-rc.12`, ctx(releaseCommit)), null);
  deepStrictEqual(commandVerdict(command, ctx({ ...releaseCommit, subject: "feat: main's own commit" })), refused("push"));
  deepStrictEqual(commandVerdict(command, ctx({ ...releaseCommit, releaseOverMain: false })), refused("push"));
  deepStrictEqual(commandVerdict(command, ctx({ ...releaseCommit, branch: "side" })), refused("push"));
  deepStrictEqual(commandVerdict(command, ctx({ ...releaseCommit, mainCheckout: false })), refused("push"));
});

test("a candidate branch names the version its commit carries and an attempt from 1, never the commit", () => {
  const releaseCommit = { ...RELEASE, onMain: false };
  for (const name of ["v0.19.80-rc.1", "v0.19.7-rc.1", "v0.19.79-rc.0", "v0.19.79-rc.01", "v0.19.79-rc", "0.19.79-rc.1",
    "v0.19.79", SHA.slice(0, 12), SHA]) {
    deepStrictEqual(commandVerdict(`git push origin ${SHA}:refs/heads/candidate/${name}`, ctx(releaseCommit)),
      refused("push"), name);
  }
  deepStrictEqual(commandVerdict(`git push origin ${SHA}:refs/heads/candidate/v0.19.79-rc.1`,
    ctx({ ...releaseCommit, version: "" })), refused("push"), "a commit whose version cannot be read");
});

test("the named commit is the one judged, not HEAD", () => {
  const seen = [];
  const c = { ...ctx(), state: (dir, rev) => { seen.push(rev); return RELEASE; } };
  commandVerdict(`git push origin ${SHA}:refs/heads/main`, c);
  commandVerdict("git push origin HEAD", c);
  deepStrictEqual(seen, [SHA, "HEAD"]);
});

test("a release commit is pushed only from main in the main checkout", () => {
  deepStrictEqual(commandVerdict("git push origin HEAD", ctx({ ...RELEASE, branch: "release" })), refused("push"));
  deepStrictEqual(commandVerdict("git push origin HEAD", ctx({ ...RELEASE, mainCheckout: false })), refused("push"));
});

test("the push is judged in the directory git -C or an earlier cd names", () => {
  const seen = [];
  const c = { ...ctx(), state: (dir) => { seen.push(dir); return RELEASE; } };
  commandVerdict("git -C /elsewhere push origin HEAD", c);
  commandVerdict("cd /other && git push origin HEAD", c);
  commandVerdict("cd sub; git -C deeper push origin HEAD", c);
  deepStrictEqual(seen, ["/elsewhere", "/other", "/repo/sub/deeper"]);
});

test("with no server.pid, only the pid file or the port names the server", () => {
  deepStrictEqual(commandVerdict("kill 4242", ctx(RELEASE, "")), null);
  deepStrictEqual(commandVerdict("kill $(lsof -ti :9443)", ctx(RELEASE, "")), refused("stop"));
});

test("a pkill -f that reaches JClaw only through its command line says so, and points at pgrep -fl", () => {
  deepStrictEqual(commandVerdict("pkill -f playwright", ctx(RELEASE, "4242", ARGV + " /x/playwright-core.jar")), refused("stopMatch"));
  strictEqual(REASONS.stopMatch.includes("pgrep -fl"), true);
  strictEqual(REASONS.stopMatch.includes("JCLAW_OPERATOR_APPROVED=1"), true);
  deepStrictEqual(commandVerdict("JCLAW_OPERATOR_APPROVED=1 pkill -f playwright",
    ctx(RELEASE, "4242", ARGV + " /x/playwright-core.jar")), null);
  deepStrictEqual(commandVerdict("pkill java", ctx()), refused("stop"));
});

test("with no server command line, pkill -f is judged by the name java alone", () => {
  deepStrictEqual(commandVerdict("pkill -f vitest", ctx(RELEASE, "", "")), null);
  deepStrictEqual(commandVerdict("pkill java", ctx(RELEASE, "", "")), refused("stop"));
  deepStrictEqual(commandVerdict("pkill -f java", ctx(RELEASE, "", "")), refused("stop"));
  deepStrictEqual(commandVerdict("pkill -fv vitest", ctx(RELEASE, "", "")), refused("stop"));
  deepStrictEqual(commandVerdict("pkill -fv java", ctx(RELEASE, "", "")), null);
});

test("the server's command line is read only for a pkill -f its name does not settle", () => {
  let reads = 0;
  const c = { ...ctx(), serverArgv: () => { reads++; return ARGV; } };
  for (const command of ["pkill java", "pkill -f java", "pkill node", "killall -m node", "kill 4242", "git status"]) {
    commandVerdict(command, c);
  }
  strictEqual(reads, 0);
  deepStrictEqual(commandVerdict("pkill -f vitest", c), null);
  strictEqual(reads, 1);
});

test("a Jira MCP transition moves a JF ticket only to To Do, In Progress or Review", () => {
  const c = ctx();
  const move = (issue_key, transition_id, tool_name = "mcp__jira-confluence__jira_transition_issue") =>
    hookVerdict({ tool_name, tool_input: { issue_key, transition_id } }, c);
  for (const id of ["11", "21", "41", 41, " 41 "]) deepStrictEqual(move("JF-504", id), null, String(id));
  for (const id of ["31", 31, "51", "", undefined]) deepStrictEqual(move("JF-504", id), refused("done"), String(id));
  deepStrictEqual(move("JF-504", "31", "jira-confluence__jira_transition_issue"), refused("done"));
  for (const key of ["JLS-20", "JCLAW-1413"]) deepStrictEqual(move(key, "31"), null, key);
  deepStrictEqual(move(" jf-504", "31"), refused("done"));
  deepStrictEqual(hookVerdict({ tool_name: "mcp__jira-confluence__jira_get_transitions",
    tool_input: { issue_key: "JF-504" } }, c), null);
});

test("Claude Code hands the Jira transition tool to the guard, and a guard that fails on one refuses it", () => {
  const settings = JSON.parse(readFileSync(join(ROOT, ".claude", "settings.json"), "utf8"));
  const guarded = settings.hooks.PreToolUse.filter((h) => h.hooks.some((x) => x.command.includes("policy-guard.mjs")));
  strictEqual(guarded.some((h) => new RegExp(`^(?:${h.matcher})$`).test("mcp__jira-confluence__jira_transition_issue")), true);
  const truncated = '{"tool_name":"mcp__jira-confluence__jira_transition_issue","tool_input":{"issue_key":"JF-504"';
  const run = spawnSync("node", [GUARD, "hook"], { input: truncated, encoding: "utf8" });
  strictEqual(JSON.parse(run.stdout).hookSpecificOutput.permissionDecision, "deny");
});

test("the transition tool takes a JF move by its name too, in any case, and refuses Done by name", () => {
  const move = (transition_id) => hookVerdict({ tool_name: "mcp__jira-confluence__jira_transition_issue",
    tool_input: { issue_key: "JF-504", transition_id } }, ctx());
  for (const name of ["To Do", "In Progress", "Review", "in progress", "REVIEW", " to do "]) {
    deepStrictEqual(move(name), null, name);
  }
  for (const name of ["Done", "done", " DONE ", "Closed", "In  Progress"]) deepStrictEqual(move(name), refused("done"), name);
});

test("jira_update_issue moves a JF ticket only to To Do, In Progress or Review, by its transition or a status in its fields", () => {
  const c = ctx();
  const update = (tool_input, tool_name = "mcp__jira-confluence__jira_update_issue") =>
    hookVerdict({ tool_name, tool_input: { issue_key: "JF-504", ...tool_input } }, c);
  for (const transition of ["Done", "done", " DONE ", "31", 31, "Closed", "51"]) {
    deepStrictEqual(update({ transition }), refused("done"), String(transition));
  }
  deepStrictEqual(update({ transition: "Done" }, "jira-confluence__jira_update_issue"), refused("done"));
  for (const fields of ['{"status": "Done"}', '{"status": "31"}', '{"status": 31}', '{"status": {"name": "done"}}',
    '{"status": {"id": "31"}}', '{"status": {"name": "Review", "id": "31"}}', { status: "Done" },
    '{"summary": "x", "status": "Done"}']) {
    deepStrictEqual(update({ fields }), refused("done"), JSON.stringify(fields));
    deepStrictEqual(update({ additional_fields: fields }), refused("done"), JSON.stringify(fields));
  }
  deepStrictEqual(update({ transition: "Review", fields: '{"status": "Done"}' }), refused("done"));
  for (const transition of ["In Progress", "in progress", "Review", "To Do", "21", "41", "11", 41, null, ""]) {
    deepStrictEqual(update({ transition, fields: '{"summary": "x"}' }), null, String(transition));
  }
  for (const fields of ['{"summary": "x"}', '{"status": "Review"}', '{"status": {"name": "In Progress"}}',
    '{"status": {"id": "41"}}', '{"status": null}', '{"status": ""}', "{not json", "", '["summary"]']) {
    deepStrictEqual(update({ fields }), null, fields);
  }
  deepStrictEqual(update({ comment: "x" }), null);
  deepStrictEqual(update({ additional_fields: '{"customfield_10014": "JF-171"}' }), null);
  for (const key of ["JLS-20", "JCLAW-1413"]) deepStrictEqual(update({ issue_key: key, transition: "Done" }), null, key);
  deepStrictEqual(update({ issue_key: " jf-504", fields: '{"status": "Done"}' }), refused("done"));
});

test("a fields string JSON.parse cannot read as an object, which Python's json may, refuses a JF move only when it mentions a status", () => {
  const update = (tool_input) => hookVerdict({ tool_name: "mcp__jira-confluence__jira_update_issue",
    tool_input: { issue_key: "JF-504", ...tool_input } }, ctx());
  for (const fields of ['{"status": "Done", "x": NaN}', '{"status": "Review", "x": Infinity}', '{"Status": NaN}',
    "{status: Done}", '["status"]', '"status"']) {
    deepStrictEqual(update({ fields }), refused("done"), fields);
    deepStrictEqual(update({ additional_fields: fields }), refused("done"), fields);
  }
  for (const fields of ['{"summary": NaN}', '{"customfield_10014": Infinity}', "{not json", "   ", "null"]) {
    deepStrictEqual(update({ fields }), null, fields);
    deepStrictEqual(update({ additional_fields: fields }), null, fields);
  }
  deepStrictEqual(update({ issue_key: "JLS-20", fields: '{"status": "Done", "x": NaN}' }), null);
});

test("Claude Code hands jira_update_issue to the guard, which refuses its Done, and a guard that fails on one refuses it", () => {
  const settings = JSON.parse(readFileSync(join(ROOT, ".claude", "settings.json"), "utf8"));
  const guarded = settings.hooks.PreToolUse.filter((h) => h.hooks.some((x) => x.command.includes("policy-guard.mjs")));
  strictEqual(guarded.some((h) => new RegExp(`^(?:${h.matcher})$`).test("mcp__jira-confluence__jira_update_issue")), true);
  const run = (input) => spawnSync("node", [GUARD, "hook"], { input, encoding: "utf8" }).stdout;
  const event = (tool_input) => JSON.stringify({ tool_name: "mcp__jira-confluence__jira_update_issue",
    tool_input: { issue_key: "JF-504", ...tool_input }, cwd: ROOT });
  strictEqual(JSON.parse(run(event({ transition: "Done" }))).hookSpecificOutput.permissionDecisionReason, REASONS.done);
  strictEqual(JSON.parse(run(event({ transition: "31" }))).hookSpecificOutput.permissionDecisionReason, REASONS.done);
  strictEqual(run(event({ transition: "In Progress" })), "");
  strictEqual(run(event({ summary: "x" })), "");
  const truncated = '{"tool_name":"mcp__jira-confluence__jira_update_issue","tool_input":{"issue_key":"JF-504"';
  strictEqual(JSON.parse(run(truncated)).hookSpecificOutput.permissionDecision, "deny");
});


const SHARED = { ...RELEASE, sharedCheckout: true };
const OWN_WORKTREE = { ...RELEASE, mainCheckout: false, sharedCheckout: false };
const STAGES_WHOLE_TREE = ["git add -A", "git add --all", "git add --al", "git add --no-ignore-removal", "git add .",
  "git add -- .", "git add :/", "git add -A .", "git add -vA", "git add -u", "git add --update", "/usr/bin/git add -A",
  "git -C /repo add -A", "cd /repo && git add -A && git commit -m x", "git commit -a -m x", "git commit -am x",
  "git commit -S -am x", "git commit --all -m x", "git commit -m x ."];
const STAGES_NAMED = ["git add AGENTS.md docs/agents/testing.md", "git add -A frontend/new-dir",
  "git add -u bin/policy-guard.mjs", "git add -p", "git add -N new.txt", "git add --pathspec-from-file=staged.txt",
  "git add --chmod +x bin/new.sh", "git commit -m x", "git commit -m -a", "git commit -m .",
  "git commit -F - <<'EOF'\n-a\nEOF", "git commit --amend --no-edit", "git commit -S -m x AGENTS.md"];

test("in the checkout other sessions share, an add or a commit that takes the whole tree is refused", () => {
  for (const command of STAGES_WHOLE_TREE) deepStrictEqual(commandVerdict(command, ctx(SHARED)), refused("stageAll"), command);
});

test("in the shared checkout, staging named files or hunks is allowed", () => {
  for (const command of STAGES_NAMED) deepStrictEqual(commandVerdict(command, ctx(SHARED)), null, command);
});

test("in the shared checkout, the guard, a hook or the Jenkinsfile is edited unrefused", () => {
  for (const command of ["echo x > .githooks/pre-push", "sed -i '' s/a/b/ bin/policy-guard.mjs"]) {
    deepStrictEqual(commandVerdict(command, ctx(SHARED)), null, command);
  }
  deepStrictEqual(hookVerdict({ tool_name: "Edit", tool_input: { file_path: "/repo/Jenkinsfile" } }, ctx(SHARED)), null);
});

const MERGES_TICKET = ["git merge --ff-only bug/JF-7", "git merge --ff-only epic/JF-198/story/JF-354",
  "/usr/bin/git merge --ff-only task/JF-1580", "git merge bug/JF-7", 'git merge --no-ff -m "land it" story/JF-9',
  "git merge --ff-only refs/heads/bug/JF-7", "git merge --ff-only heads/epic/JF-1429/task/JF-1580",
  "git -C /repo merge --ff-only bug/JF-7", "cd /repo && git merge --ff-only bug/JF-7", "rtk git merge --ff-only bug/JF-7"];

test("in the shared checkout, a git merge of a ticket's branch is refused and points to ./jclaw.sh land", () => {
  for (const command of MERGES_TICKET) deepStrictEqual(commandVerdict(command, ctx(SHARED)), refused("landing"), command);
  strictEqual(REASONS.landing.includes("./jclaw.sh land <branch>"), true);
});

test("in the shared checkout, a merge of a branch that is no ticket's, and ./jclaw.sh land, are allowed", () => {
  for (const command of ["git merge --ff-only sonar-fixes", "git merge --ff-only quality-sweep", "git merge wcag-fixes",
    "git merge --ff-only agent/JF-7", "git merge --ff-only origin/renovate/pnpm-11.x", "git merge --ff-only epic/JF-198",
    `git merge --ff-only ${SHA}`, "git merge -m bug/JF-7 sonar-fixes", "git merge --abort",
    "git merge-base --is-ancestor main bug/JF-7", "./jclaw.sh land bug/JF-7", "./jclaw.sh land epic/JF-198/story/JF-354",
    "cd /repo && ./jclaw.sh land task/JF-1580 > /tmp/land.log 2>&1"]) {
    deepStrictEqual(commandVerdict(command, ctx(SHARED)), null, command);
  }
});

test("in a worktree of the session's own, a merge of a ticket's branch is allowed, unless its directory is a variable", () => {
  for (const command of MERGES_TICKET) deepStrictEqual(commandVerdict(command, ctx(OWN_WORKTREE)), null, command);
  for (const command of ['git -C "$MAIN" merge --ff-only bug/JF-7', 'cd "$MAIN" && git merge --ff-only bug/JF-7',
    "cd - && git merge --ff-only epic/JF-198/story/JF-354"]) {
    deepStrictEqual(commandVerdict(command, ctx(OWN_WORKTREE)), refused("landing"), command);
  }
  deepStrictEqual(commandVerdict('git -C "$WT" merge --ff-only sonar-fixes', ctx(OWN_WORKTREE)), null);
});

test("the live hook refuses a merge of a ticket's branch in this repository's main checkout, and not in a worktree", () => {
  const merge = (cwd) => hookVerdict({ tool_name: "Bash", tool_input: { command: "git merge --ff-only bug/JF-7" }, cwd });
  const common = spawnSync("git", ["-C", ROOT, "rev-parse", "--path-format=absolute", "--git-common-dir"],
    { encoding: "utf8" }).stdout.trim();
  deepStrictEqual(merge(dirname(common)), refused("landing"));
  const scratch = mkdtempSync(join(tmpdir(), "policy-guard-merge-"));
  try {
    spawnSync("git", ["init", "-q", scratch]);
    deepStrictEqual(merge(scratch), null);
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
});

const FORCE_DELETES_TICKET = ["git branch -D story/JF-1", "git branch -D epic/JF-1/story/JF-2", "/usr/bin/git branch -D bug/JF-57",
  "git branch --delete --force task/JF-1580", "git branch --force --delete task/JF-1580", "git branch --del --forc bug/JF-7",
  "git branch -d -f bug/JF-7", "git branch -f -d bug/JF-7", "git branch -df bug/JF-7", "git branch -fd bug/JF-7",
  "git branch -Df bug/JF-7", "git branch bug/JF-7 -D", "git branch -D -- bug/JF-7", "git branch -D sonar-fixes bug/JF-7",
  "git -C /repo branch -D bug/JF-7", "cd /repo && git branch -D bug/JF-7", "rtk git branch -D bug/JF-7",
  "git worktree remove .claude/worktrees/bug/JF-7 && git branch -D bug/JF-7"];

test("git branch -D of a ticket's branch is refused anywhere, and points to -d and ./jclaw.sh land", () => {
  for (const state of [SHARED, OWN_WORKTREE]) {
    for (const command of FORCE_DELETES_TICKET) deepStrictEqual(commandVerdict(command, ctx(state)), refused("branchForce"), command);
  }
  strictEqual(REASONS.branchForce.includes("git branch -d"), true);
  strictEqual(REASONS.branchForce.includes("./jclaw.sh land <branch>"), true);
});

test("git branch -d of a ticket's branch, and -D of a branch that is no ticket's, are allowed", () => {
  for (const command of ["git branch -d bug/JF-7", "git branch --delete epic/JF-198/story/JF-354", "git branch --d bug/JF-7",
    "git branch -d story/JF-1 task/JF-2", "git branch -D sonar-fixes", "git branch -D agent/JF-7", "git branch -D epic/JF-198",
    "git branch -D quality-sweep wcag-fixes", "git branch --delete --force renovate/pnpm-11.x", "git branch -dr origin/bug/JF-7",
    "git branch --show-current", "git branch -v", "git commit -m \"git branch -D bug/JF-7\""]) {
    deepStrictEqual(commandVerdict(command, ctx(SHARED)), null, command);
  }
});

test("a forced git branch delete whose names the shell or xargs supplies is refused, and an unforced one is allowed", () => {
  for (const command of ["git branch -D $B", 'git branch -D "$b"', "git branch -D ${BRANCH}",
    'git branch -D $(git branch --list "story/*")', "git branch -D `git branch --list 'bug/*'`",
    "for b in $(git branch --list 'story/*'); do git branch -D \"$b\"; done",
    "git branch --list 'epic/*' | while read -r b; do git branch --delete --force \"$b\"; done",
    "git branch --list 'epic/*' | xargs git branch -D", "git branch --list 'bug/*' | xargs -n1 git branch -D",
    "git branch --list 'task/*' | xargs -I{} git branch -df {}"]) {
    deepStrictEqual(commandVerdict(command, ctx(SHARED)), refused("branchForce"), command);
  }
  for (const command of ['git branch -d "$b"', "git branch -d $B", "for b in $(git branch --list 'story/*'); do git branch -d \"$b\"; done",
    "git branch --list 'epic/*' | xargs git branch -d", 'git branch -m "$OLD" sonar-fixes']) {
    deepStrictEqual(commandVerdict(command, ctx(SHARED)), null, command);
  }
});

test("a forced git branch that overwrites a ticket's branch is refused: -f setting it, and -M or -C onto it", () => {
  for (const command of ["git branch -f story/JF-1 main", "git branch -f story/JF-1", "git branch --force bug/JF-7 HEAD~1",
    "git branch --forc epic/JF-1/story/JF-2 origin/main", "git branch story/JF-1 main -f", "git branch -f -- bug/JF-7 main",
    'git branch -f "$b" main', "git branch -M old bug/JF-7", "git branch -M bug/JF-7", "git branch old bug/JF-7 -M",
    "git branch -C old task/JF-1580", "git branch --move --force old bug/JF-7", "git branch --mo --forc old bug/JF-7",
    "git branch -m -f old bug/JF-7", "git branch -mf old bug/JF-7", "git branch --copy --force old bug/JF-7",
    "git branch --cop --forc old bug/JF-7", "git branch -cf old bug/JF-7", "echo bug/JF-7 | xargs git branch -f"]) {
    for (const state of [SHARED, OWN_WORKTREE]) {
      deepStrictEqual(commandVerdict(command, ctx(state)), refused("branchForce"), command);
    }
  }
  strictEqual(REASONS.branchForce.includes("git branch -f, -M or -C"), true);
});

test("an unforced move or copy onto a ticket's branch, and a forced one onto any other branch, are allowed", () => {
  for (const command of ["git branch -m old bug/JF-7", "git branch --move old bug/JF-7", "git branch -c old bug/JF-7",
    "git branch --copy story/JF-1 story/JF-2", "git branch story/JF-1 main", "git branch -f sonar-fixes main",
    "git branch -f sonar-fixes story/JF-1", "git branch --force quality-sweep bug/JF-7", "git branch -M bug/JF-7 renamed",
    "git branch -C story/JF-1 backup", "git branch -M old agent/JF-7", "git branch -u origin/bug/JF-7 bug/JF-7",
    "git branch --format='%(refname)' --list 'bug/*'"]) {
    deepStrictEqual(commandVerdict(command, ctx(SHARED)), null, command);
  }
});

test("a forced git branch whose target is a brace, a glob, @{-N} or xargs' {} counts it as a ticket's", () => {
  for (const command of ["git branch -D story/JF-{1,2}", "git branch -D {story,bug}/JF-7", "git branch -D @{-1}",
    "git branch --list 'bug/*' | xargs -I{} sh -c 'git branch -D {}'", "git branch -D 'story/*'",
    "git branch -f @{-1} main", "git branch -M old {story,bug}/JF-7"]) {
    deepStrictEqual(commandVerdict(command, ctx(SHARED)), refused("branchForce"), command);
  }
  for (const command of ["git branch -D sonar-fixes", "git branch -D quality-sweep", "git branch -d story/JF-{1,2}",
    "git branch -d @{-1}", "git branch --list 'bug/*' | xargs -I{} sh -c 'git branch -d {}'",
    "git branch -f sonar-fixes @{-1}"]) {
    deepStrictEqual(commandVerdict(command, ctx(SHARED)), null, command);
  }
});

const RESETS_TICKET = ["git worktree add -B story/JF-1 .claude/worktrees/story/JF-1 HEAD",
  "git worktree add -B epic/JF-171/task/JF-1581 .claude/worktrees/epic/JF-171/task/JF-1581 HEAD",
  "git worktree add -Bbug/JF-7 ../wt", "git worktree add -f -B bug/JF-7 ../wt", "git worktree add -fB bug/JF-7 ../wt",
  'git worktree add -B "$BRANCH" "$WT" HEAD', "git -C /repo worktree add -B bug/JF-7 ../wt main",
  "git checkout -B bug/JF-7", "git checkout -B bug/JF-7 main", "git checkout -Bbug/JF-7", "git checkout -qB bug/JF-7 main",
  "git checkout -B @{-1}", "cd /repo && git checkout -B task/JF-1580 origin/main", "git switch -C bug/JF-7",
  "git switch -C bug/JF-7 main", "git switch -Cbug/JF-7", "git switch --force-create bug/JF-7 main",
  "git switch --force-c story/JF-1", "git switch --force-create=bug/JF-7", "git -C /repo switch -C bug/JF-7",
  "git switch -C {story,bug}/JF-7", "echo bug/JF-7 | xargs git checkout -B"];

test("git checkout -B, git switch -C and git worktree add -B of a ticket's branch are refused anywhere, as git branch -f is", () => {
  for (const state of [SHARED, OWN_WORKTREE]) {
    for (const command of RESETS_TICKET) deepStrictEqual(commandVerdict(command, ctx(state)), refused("branchForce"), command);
  }
  strictEqual(REASONS.branchForce.includes("git checkout -B, git switch -C and git worktree add -B"), true);
  strictEqual(REASONS.branchForce.includes("git worktree add <path> <branch>"), true);
});

test("creating a ticket's branch with -b or -c, checking one out, and resetting a branch no ticket owns are allowed", () => {
  for (const command of ["git worktree add -b story/JF-1 .claude/worktrees/story/JF-1 HEAD",
    "git worktree add -b epic/JF-171/task/JF-1581 .claude/worktrees/epic/JF-171/task/JF-1581 HEAD",
    "git worktree add .claude/worktrees/bug/JF-7 bug/JF-7", "git worktree add -B sonar-fixes ../jclaw-sonar HEAD",
    "git worktree add --detach ../scratch HEAD", "git worktree list", "git worktree remove .claude/worktrees/bug/JF-7",
    "git checkout -b bug/JF-7", "git checkout -b bug/JF-7 main", "git checkout bug/JF-7", "git checkout -B sonar-fixes",
    "git checkout -bB-notes", "git checkout -- story/JF-1", "git switch -c bug/JF-7", "git switch -c bug/JF-7 main",
    "git switch bug/JF-7", "git switch -C quality-sweep main", "git switch --force bug/JF-7",
    "git switch --create bug/JF-7"]) {
    deepStrictEqual(commandVerdict(command, ctx(SHARED)), null, command);
  }
});

test("the live hook refuses git branch -D of a ticket's branch and lets -d through", () => {
  const run = (command) => spawnSync("node", [GUARD, "hook"],
    { input: JSON.stringify({ tool_name: "Bash", tool_input: { command }, cwd: ROOT }), encoding: "utf8" }).stdout;
  strictEqual(JSON.parse(run("git branch -D epic/JF-1/story/JF-2")).hookSpecificOutput.permissionDecisionReason,
    REASONS.branchForce);
  strictEqual(run("git branch -d epic/JF-1/story/JF-2"), "");
  for (const command of ["git branch --list 'story/*' | xargs git branch -D", "git branch -f story/JF-1 main",
    "git branch -M old bug/JF-7", "git branch -D story/JF-{1,2}", "git worktree add -B story/JF-1 ../wt HEAD",
    "git checkout -B bug/JF-7 main", "git switch -C bug/JF-7"]) {
    strictEqual(JSON.parse(run(command)).hookSpecificOutput.permissionDecisionReason, REASONS.branchForce, command);
  }
  const crashed = spawnSync("node", [GUARD, "hook"], { input: "{not json git branch -D bug/JF-7", encoding: "utf8" });
  strictEqual(JSON.parse(crashed.stdout).hookSpecificOutput.permissionDecision, "deny");
});

test("in a worktree of the session's own, an add or a commit of the whole tree is allowed", () => {
  for (const command of STAGES_WHOLE_TREE) deepStrictEqual(commandVerdict(command, ctx(OWN_WORKTREE)), null, command);
});

test("the shared checkout is this repository's main checkout, not the main working tree of any repository", () => {
  const scratch = mkdtempSync(join(tmpdir(), "policy-guard-stage-"));
  try {
    spawnSync("git", ["init", "-q", scratch]);
    const addAll = (cwd) => hookVerdict({ tool_name: "Bash", tool_input: { command: "git add -A" }, cwd });
    deepStrictEqual(addAll(scratch), null);
    const common = spawnSync("git", ["-C", ROOT, "rev-parse", "--path-format=absolute", "--git-common-dir"],
      { encoding: "utf8" }).stdout.trim();
    deepStrictEqual(addAll(dirname(common)), refused("stageAll"));
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
});

test("an edit under the play1 fork is refused, whichever tool makes it", () => {
  const edits = [["Edit", { file_path: "/opt/play1/framework/src/play/Play.java" }],
    ["Write", { file_path: "/opt/play1/framework/new-file.txt" }], ["MultiEdit", { file_path: "/opt/play1/build.xml" }],
    ["NotebookEdit", { notebook_path: "/opt/play1/notes.ipynb" }], ["Edit", { file_path: "/repo/../opt/play1/build.xml" }]];
  for (const [tool_name, tool_input] of edits) {
    deepStrictEqual(hookVerdict({ tool_name, tool_input }, ctx()), refused("fork"), `${tool_name} ${JSON.stringify(tool_input)}`);
  }
});

test("an edit in this repository, a read of the fork, and a path that only starts with the fork's name are allowed", () => {
  deepStrictEqual(hookVerdict({ tool_name: "Edit", tool_input: { file_path: "/repo/AGENTS.md" } }, ctx()), null);
  deepStrictEqual(hookVerdict({ tool_name: "Read", tool_input: { file_path: "/opt/play1/build.xml" } }, ctx()), null);
  deepStrictEqual(hookVerdict({ tool_name: "Write", tool_input: { file_path: "/opt/play1-old/x.txt" } }, ctx()), null);
});

test("a symlink or a relative path that lands in the fork is refused", () => {
  const scratch = mkdtempSync(join(tmpdir(), "policy-guard-fork-"));
  try {
    const fork = join(scratch, "play1");
    const repo = join(scratch, "repo");
    mkdirSync(join(fork, "framework"), { recursive: true });
    mkdirSync(repo);
    symlinkSync(join(fork, "framework"), join(repo, "fw"));
    const c = { ...ctx(), cwd: repo, forkDir: fork };
    const write = (file_path) => hookVerdict({ tool_name: "Write", tool_input: { file_path } }, c);
    deepStrictEqual(write(join(repo, "fw", "Play.java")), refused("fork"));
    deepStrictEqual(write("fw/not-yet/new.txt"), refused("fork"));
    deepStrictEqual(write("../play1/new.txt"), refused("fork"));
    deepStrictEqual(write("src/new.txt"), null);
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
});

test("a shell write through a symlink or a relative path into the fork is refused, and a read through one is allowed", () => {
  const scratch = mkdtempSync(join(tmpdir(), "policy-guard-fork-shell-"));
  try {
    const fork = join(scratch, "play1");
    const repo = join(scratch, "repo");
    mkdirSync(join(fork, "framework"), { recursive: true });
    mkdirSync(repo);
    symlinkSync(join(fork, "framework"), join(repo, "fw"));
    const c = { ...ctx(), cwd: repo, forkDir: fork };
    deepStrictEqual(commandVerdict("cp x.jar fw/", c), refused("fork"));
    deepStrictEqual(commandVerdict("echo x > fw/new.txt", c), refused("fork"));
    deepStrictEqual(commandVerdict("rm ../play1/build.xml", c), refused("fork"));
    deepStrictEqual(commandVerdict("cat fw/Play.java", c), null);
    deepStrictEqual(commandVerdict("cp x.jar lib/", c), null);
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
});

test("a session whose directory is in the fork may read there and nothing else", () => {
  const c = { ...ctx(), cwd: "/opt/play1/framework" };
  deepStrictEqual(commandVerdict("rm build.xml", c), refused("fork"));
  deepStrictEqual(commandVerdict("echo x > x.txt", c), refused("fork"));
  deepStrictEqual(commandVerdict("ls -la && git status", c), null);
});

test("hookVerdict reads Bash commands and Jira transitions, and lets every edit outside the fork through, an imported skill's included", () => {
  const c = ctx();
  deepStrictEqual(hookVerdict({ tool_name: "Bash", tool_input: { command: "git push" } }, c), refused("push"));
  deepStrictEqual(hookVerdict({ tool_name: "Write", tool_input: { file_path: "/repo/skills/git/a.md" } }, c), null);
  deepStrictEqual(hookVerdict({ tool_name: "Edit", tool_input: { file_path: "/repo/skills/humanizer/SKILL.md" } }, c), null);
  deepStrictEqual(hookVerdict({ tool_name: "NotebookEdit", tool_input: { notebook_path: "/repo/skills/git/n.ipynb" } }, c), null);
  deepStrictEqual(hookVerdict({ tool_name: "Read", tool_input: { file_path: "/repo/skills/git/a.md" } }, c), null);
});

test("the hook prints Claude Code's deny decision with the rule's reason, and nothing for an allowed call", () => {
  const run = (event) => spawnSync("node", [GUARD, "hook"], { input: JSON.stringify(event), encoding: "utf8" });
  const denied = run({ tool_name: "Bash", tool_input: { command: "git push --force origin main" }, cwd: ROOT });
  strictEqual(denied.status, 0);
  strictEqual(denied.stdout, `${JSON.stringify({ hookSpecificOutput: { hookEventName: "PreToolUse",
    permissionDecision: "deny", permissionDecisionReason: "Pushing is /deploy's job (AGENTS.md Policy): stop at the "
    + "local commit and report its hash. The guard passes only a \"Release vX.Y.Z\" commit on main pushed to origin or "
    + "github as HEAD or by its full sha, its vX.Y.Z tag pushed alone, /release-check's candidate/v<version>-rc.<N> "
    + "branch on origin for a release commit over main that carries that version, and the deletion of renovate/* and "
    + "candidate/* branches. main reaches Jenkins between releases through ./jclaw.sh land or node bin/main-build.mjs, "
    + "never a push typed by hand."
    } })}\n`);
  const allowed = run({ tool_name: "Bash", tool_input: { command: "git status" }, cwd: ROOT });
  strictEqual(allowed.status, 0);
  strictEqual(allowed.stdout, "");
});

test("a hook input the guard cannot read is refused only when it mentions what the guard protects", () => {
  const run = (input) => spawnSync("node", [GUARD, "hook"], { input, encoding: "utf8" });
  strictEqual(JSON.parse(run("{not json git push").stdout).hookSpecificOutput.permissionDecision, "deny");
  strictEqual(run("{not json ls").stdout, "");
  for (const command of ["jclaw restart", "~/.local/bin/jclaw --dev stop", "bash ~/.local/bin/jclaw stop", "pkill java",
    "./gradlew --stop", "git merge --ff-only bug/JF-7"]) {
    strictEqual(JSON.parse(run(`{not json ${command}`).stdout).hookSpecificOutput.permissionDecision, "deny", command);
  }
  for (const command of ["jclaw status", "ls ~/.jclaw/jclaw", "cd ~/Programming/jclaw && ls", "git merge-base main HEAD"]) {
    strictEqual(run(`{not json ${command}`).stdout, "", command);
  }
});

test("on a crash, a jclaw stop is still refused in JSON-escaped command text, and the end of the command ends it", () => {
  const run = (command, rest = "") => spawnSync("node", [GUARD, "hook"],
    { input: `{"tool_name":"Bash","tool_input":{"command":${JSON.stringify(command)}${rest}`, encoding: "utf8" });
  for (const command of ["cd /x\njclaw restart", "cd /x\n\tjclaw stop", "jclaw --backend-port 8080 restart",
    '"jclaw" restart', "jclaw.cmd restart"]) {
    strictEqual(JSON.parse(run(command).stdout).hookSpecificOutput.permissionDecision, "deny", command);
  }
  for (const command of ["jclaw status | grep restart", "jclaw status; echo stop", "ls ~/.jclaw/jclaw\nls restart.log"]) {
    strictEqual(run(command).stdout, "", command);
  }
  strictEqual(run("jclaw status", ',"description":"then restart"').stdout, "");
});

test("a command named like a method every object has is judged as any other", () => {
  for (const command of ['git commit -m "fix: the `toString` of a record"', "constructor", "valueOf x > notes.md", "hasOwnProperty -i a", "git constructor x"]) {
    strictEqual(commandVerdict(command, ctx()), null, command);
  }
});

test("the live hook reads the server's command line for pkill -f without failing", () => {
  const run = (command) => spawnSync("node", [GUARD, "hook"],
    { input: JSON.stringify({ tool_name: "Bash", tool_input: { command }, cwd: ROOT }), encoding: "utf8" });
  strictEqual(run("pkill -f vitest").stdout, "");
  strictEqual(JSON.parse(run("pkill java").stdout).hookSpecificOutput.permissionDecisionReason, REASONS.stop);
});

test("the live hook finds the Gradle daemons running now, and refuses pkill -f GradleDaemon only while one runs", () => {
  const run = (command) => spawnSync("node", [GUARD, "hook"],
    { input: JSON.stringify({ tool_name: "Bash", tool_input: { command }, cwd: ROOT }), encoding: "utf8" });
  const running = spawnSync("pgrep", ["-f", "org.gradle.launcher.daemon.bootstrap.GradleDaemon"]).status === 0;
  const out = run("pkill -f GradleDaemon").stdout;
  strictEqual(out === "" ? null : JSON.parse(out).hookSpecificOutput.permissionDecisionReason,
    running ? REASONS.gradleStop : null);
  strictEqual(run("pgrep -fl GradleDaemon").stdout, "");
});

test("refsVerdict passes /deploy's and /renovate's refs and refuses every other", () => {
  const zero = "0".repeat(40);
  const sha = "a".repeat(40);
  const release = () => ({ branch: "main", subject: "Release v0.19.79", mainCheckout: true, onMain: true, fastForward: true });
  const line = (l, r, s = sha) => `${l} ${s} ${r} ${zero}\n`;
  deepStrictEqual(refsVerdict(line("HEAD", "refs/heads/main"), "origin", release), null);
  deepStrictEqual(refsVerdict(line(sha, "refs/heads/main"), "github", release), null);
  deepStrictEqual(refsVerdict(line("refs/heads/main", "refs/heads/main"), "origin", release), null);
  deepStrictEqual(refsVerdict(line("refs/tags/v0.19.79", "refs/tags/v0.19.79"), "github", release), null);
  deepStrictEqual(refsVerdict(line("(delete)", "refs/heads/renovate/x", zero), "origin", release), null);
  deepStrictEqual(refsVerdict("", "origin", release), null);
  const no = (ref) => ({ ...refused("push"), ref });
  deepStrictEqual(refsVerdict(line("HEAD", "refs/heads/main"), "origin",
    () => ({ branch: "main", subject: "feat: x", mainCheckout: true })), no("refs/heads/main"));
  deepStrictEqual(refsVerdict(line("HEAD", "refs/heads/main"), "origin",
    () => ({ branch: "side", subject: "Release v0.19.79", mainCheckout: true })), no("refs/heads/main"));
  deepStrictEqual(refsVerdict(line("refs/heads/main", "refs/heads/main"), "origin",
    () => ({ branch: "main", subject: "Release v0.19.79", mainCheckout: false })), no("refs/heads/main"));
  deepStrictEqual(refsVerdict(line("refs/heads/main", "refs/heads/main"), "fork", release), no("refs/heads/main"));
  deepStrictEqual(refsVerdict(line("refs/heads/feature", "refs/heads/main"), "origin", release), no("refs/heads/main"));
  deepStrictEqual(refsVerdict(line(sha, "refs/heads/main"), "github",
    () => ({ ...release(), onMain: false })), no("refs/heads/main"));
  deepStrictEqual(refsVerdict(line(sha, "refs/heads/main"), "github",
    () => ({ ...release(), fastForward: false })), no("refs/heads/main"));
  deepStrictEqual(refsVerdict(line("(delete)", "refs/heads/main", zero), "origin", release), no("refs/heads/main"));
  deepStrictEqual(refsVerdict(line("(delete)", "refs/heads/renovate/x", zero), "github", release),
    no("refs/heads/renovate/x"));
  deepStrictEqual(refsVerdict(line("refs/tags/v1.0.0-rc1", "refs/tags/v1.0.0-rc1"), "origin", release),
    no("refs/tags/v1.0.0-rc1"));
});

test("refsVerdict passes a version tag only on the release commit of its own version, on main", () => {
  const zero = "0".repeat(40);
  const tagObject = "d".repeat(40);
  const ref = "refs/tags/v0.19.79";
  const seen = [];
  const at = (over) => (sha) => {
    seen.push(sha);
    return { branch: "main", subject: "Release v0.19.79", mainCheckout: true, onMain: true, fastForward: true, ...over };
  };
  const line = `${ref} ${tagObject} ${ref} ${zero}\n`;
  deepStrictEqual(refsVerdict(line, "origin", at({})), null);
  deepStrictEqual(refsVerdict(line, "github", at({})), null);
  deepStrictEqual(seen, [`${tagObject}^{commit}`, `${tagObject}^{commit}`]);
  const no = { ...refused("push"), ref };
  for (const subject of ["feat: unreleased work", "Release v0.19.80", "Release v0.19.79 hotfix"]) {
    deepStrictEqual(refsVerdict(line, "github", at({ subject })), no, subject);
  }
  deepStrictEqual(refsVerdict(line, "origin", at({ onMain: false })), no);
  deepStrictEqual(refsVerdict(line, "fork", at({})), no);
  deepStrictEqual(refsVerdict(`refs/tags/v0.19.78 ${tagObject} ${ref} ${zero}\n`, "origin", at({})), no);
});

test("refsVerdict passes a candidate branch named for its commit's version, on origin, created once and never moved", () => {
  const zero = "0".repeat(40);
  const sha = "a".repeat(40);
  const ref = "refs/heads/candidate/v1.0.1-rc.2";
  const onMain = () => ({ branch: "main", subject: "Release v1.0.1", mainCheckout: true, onMain: false,
    releaseOverMain: true, version: "1.0.1", fastForward: true });
  const no = { ...refused("push"), ref };
  deepStrictEqual(refsVerdict(`${sha} ${sha} ${ref} ${zero}\n`, "origin", onMain), null);
  deepStrictEqual(refsVerdict(`${sha} ${sha} ${ref} ${sha}\n`, "origin", onMain), null);
  deepStrictEqual(refsVerdict(`(delete) ${zero} ${ref} ${sha}\n`, "origin", onMain), null);
  deepStrictEqual(refsVerdict(`${sha} ${sha} ${ref} ${zero}\n`, "github", onMain), no);
  deepStrictEqual(refsVerdict(`(delete) ${zero} ${ref} ${sha}\n`, "github", onMain), no);
  deepStrictEqual(refsVerdict(`${sha} ${sha} ${ref} ${"b".repeat(40)}\n`, "origin", onMain), no);
  deepStrictEqual(refsVerdict(`HEAD ${sha} ${ref} ${zero}\n`, "origin", onMain), no);
  for (const other of ["refs/heads/candidate/v1.0.2-rc.2", `refs/heads/candidate/${sha.slice(0, 12)}`,
    "refs/heads/candidate/v1.0.1-rc.0"]) {
    deepStrictEqual(refsVerdict(`${sha} ${sha} ${other} ${zero}\n`, "origin", onMain), { ...refused("push"), ref: other });
  }
  const oldName = `refs/heads/candidate/${sha.slice(0, 12)}`;
  deepStrictEqual(refsVerdict(`(delete) ${zero} ${oldName} ${sha}\n`, "origin", onMain), null);
  deepStrictEqual(refsVerdict(`${sha} ${sha} ${ref} ${zero}\n`, "origin", () => ({ ...onMain(), releaseOverMain: false })), no);
  deepStrictEqual(refsVerdict(`${sha} ${sha} ${ref} ${zero}\n`, "origin", () => ({ ...onMain(), subject: "feat: x" })), no);
  deepStrictEqual(refsVerdict(`${sha} ${sha} ${ref} ${zero}\n`, "origin", () => ({ ...onMain(), mainCheckout: false })), no);
});

test("refsVerdict passes main's own commit on a branch named for it, on origin, created once and never moved", () => {
  const zero = "0".repeat(40);
  const sha = "a".repeat(40);
  const ref = `refs/heads/main-build/${sha}`;
  const onMain = () => ({ branch: "main", subject: "feat: x", mainCheckout: true, onMain: true });
  const no = { ...refused("push"), ref };
  deepStrictEqual(refsVerdict(`${sha} ${sha} ${ref} ${zero}\n`, "origin", onMain), null);
  deepStrictEqual(refsVerdict(`(delete) ${zero} ${ref} ${sha}\n`, "origin", onMain), null);
  deepStrictEqual(refsVerdict(`${sha} ${sha} ${ref} ${zero}\n`, "github", onMain), no);
  deepStrictEqual(refsVerdict(`(delete) ${zero} ${ref} ${sha}\n`, "github", onMain), no);
  deepStrictEqual(refsVerdict(`${sha} ${sha} ${ref} ${"b".repeat(40)}\n`, "origin", onMain), no);
  deepStrictEqual(refsVerdict(`HEAD ${sha} ${ref} ${zero}\n`, "origin", onMain), no);
  deepStrictEqual(refsVerdict(`${sha} ${sha} ${ref} ${zero}\n`, "origin", () => ({ ...onMain(), onMain: false })), no);
  deepStrictEqual(refsVerdict(`${sha} ${sha} ${ref} ${zero}\n`, "origin", () => ({ ...onMain(), branch: "side" })), no);
  deepStrictEqual(refsVerdict(`${sha} ${sha} ${ref} ${zero}\n`, "origin", () => ({ ...onMain(), mainCheckout: false })), no);
  for (const other of [`refs/heads/main-build/${"b".repeat(40)}`, `refs/heads/main-build/${sha.slice(0, 12)}`, "refs/heads/main-build/x"]) {
    deepStrictEqual(refsVerdict(`${sha} ${sha} ${other} ${zero}\n`, "origin", onMain), { ...refused("push"), ref: other });
  }
});

const inScratchRepo = (body) => {
  const scratch = mkdtempSync(join(tmpdir(), "policy-guard-"));
  try {
    const env = { ...process.env, GIT_CONFIG_GLOBAL: "/dev/null", GIT_CONFIG_NOSYSTEM: "1", JCLAW_SKIP_TESTS: "1" };
    const git = (cwd, ...args) => spawnSync("git", args, { cwd, env, encoding: "utf8" });
    const work = join(scratch, "work");
    for (const bare of ["origin.git", "github.git"]) git(scratch, "init", "-q", "--bare", "-b", "main", bare);
    git(scratch, "init", "-q", "-b", "main", work);
    for (const [k, v] of [["user.name", "t"], ["user.email", "t@example.invalid"], ["commit.gpgsign", "false"],
      ["tag.gpgsign", "false"], ["core.hooksPath", ".githooks"]]) git(work, "config", k, v);
    mkdirSync(join(work, ".githooks"));
    mkdirSync(join(work, "bin"));
    copyFileSync(join(ROOT, ".githooks", "pre-push"), join(work, ".githooks", "pre-push"));
    chmodSync(join(work, ".githooks", "pre-push"), 0o755);
    copyFileSync(GUARD, join(work, "bin", "policy-guard.mjs"));
    git(work, "add", "-A");
    git(work, "commit", "-q", "-m", "feat: work");
    git(work, "remote", "add", "origin", join(scratch, "origin.git"));
    git(work, "remote", "add", "github", join(scratch, "github.git"));
    body({ scratch, work, git, env });
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
};

test("the live hook judges pkill -f against the command line of the process server.pid names", () => {
  inScratchRepo(({ work }) => {
    const marker = `policy-guard-marker-${process.pid}`;
    const child = spawn(process.execPath, ["-e", "setInterval(() => {}, 1000)", marker], { stdio: "ignore" });
    try {
      writeFileSync(join(work, "server.pid"), `${child.pid}\n`);
      const run = (command) => spawnSync("node", [GUARD, "hook"],
        { input: JSON.stringify({ tool_name: "Bash", tool_input: { command }, cwd: work }), encoding: "utf8" });
      strictEqual(JSON.parse(run(`pkill -f ${marker}`).stdout).hookSpecificOutput.permissionDecisionReason, REASONS.stopMatch);
      strictEqual(run("pkill -f unrelated").stdout, "");
    } finally {
      child.kill();
    }
  });
});

test("through git itself, the pre-push hook lets /deploy's pushes out and refuses the rest", () => {
  inScratchRepo(({ scratch, work, git }) => {
    const notRelease = git(work, "push", "origin", "HEAD");
    strictEqual(notRelease.status, 1);
    strictEqual(notRelease.stderr.split("\n")[0], `[jclaw pre-push] Refused refs/heads/main: ${REASONS.push}`);

    git(work, "commit", "-q", "--allow-empty", "-m", "Release v0.0.1");
    strictEqual(git(work, "push", "origin", "HEAD").status, 0);
    strictEqual(git(work, "push", "github", "HEAD").status, 0);
    strictEqual(git(scratch, "--git-dir=origin.git", "log", "-1", "--format=%s", "main").stdout.trim(), "Release v0.0.1");

    git(work, "tag", "-a", "v0.0.1", "-m", "Release v0.0.1");
    strictEqual(git(work, "push", "origin", "refs/tags/v0.0.1").status, 0);
    strictEqual(git(work, "push", "github", "refs/tags/v0.0.1").status, 0);

    for (const b of ["renovate/x", "feature"]) git(scratch, "--git-dir=origin.git", "branch", b, "main");
    strictEqual(git(work, "push", "origin", "--delete", "renovate/x").status, 0);
    strictEqual(git(work, "push", "origin", "--delete", "feature").status, 1);
    strictEqual(git(work, "push", "origin", "HEAD:refs/heads/other").status, 1);

    git(work, "commit", "-q", "--allow-empty", "-m", "Release v0.0.2");
    git(work, "worktree", "add", "-q", "-b", "side", join(scratch, "wt"));
    strictEqual(git(join(scratch, "wt"), "push", "origin", "main").status, 1);
    strictEqual(git(work, "push", "origin", "HEAD").status, 0);
  });
});

test("through git itself, a version tag goes out only on main's release commit of its own version", () => {
  inScratchRepo(({ scratch, work, git }) => {
    const hook = (command) => spawnSync("node", [GUARD, "hook"],
      { input: JSON.stringify({ tool_name: "Bash", tool_input: { command }, cwd: work }), encoding: "utf8" }).stdout;
    const refusedTag = (tag) => {
      const push = git(work, "push", "origin", `refs/tags/${tag}`);
      strictEqual(push.status, 1, tag);
      strictEqual(push.stderr.split("\n")[0], `[jclaw pre-push] Refused refs/tags/${tag}: ${REASONS.push}`);
      strictEqual(JSON.parse(hook(`/usr/bin/git push github "refs/tags/${tag}"`)).hookSpecificOutput
        .permissionDecisionReason, REASONS.push, tag);
    };
    git(work, "tag", "v0.0.7");
    git(work, "tag", "-a", "v0.0.8", "-m", "Release v0.0.8");
    refusedTag("v0.0.7");
    refusedTag("v0.0.8");

    git(work, "commit", "-q", "--allow-empty", "-m", "Release v0.0.1");
    git(work, "tag", "-a", "v0.0.2", "-m", "Release v0.0.2");
    refusedTag("v0.0.2");

    git(work, "checkout", "-q", "-b", "side");
    git(work, "commit", "-q", "--allow-empty", "-m", "Release v0.0.3");
    git(work, "tag", "-a", "v0.0.3", "-m", "Release v0.0.3");
    git(work, "checkout", "-q", "main");
    refusedTag("v0.0.3");
    strictEqual(git(scratch, "--git-dir=origin.git", "tag", "--list").stdout, "");

    git(work, "tag", "v0.0.1");
    strictEqual(hook('/usr/bin/git push origin "refs/tags/v0.0.1"'), "");
    strictEqual(git(work, "push", "origin", "refs/tags/v0.0.1").status, 0);
    strictEqual(git(scratch, "--git-dir=origin.git", "tag", "--list").stdout, "v0.0.1\n");
  });
});

// /release-check's release commit: the version bump over main's HEAD, made on a detached HEAD so main stays where it was.
const releaseCommitOverMain = (work, git, files = {}) => {
  git(work, "checkout", "-q", "--detach");
  mkdirSync(join(work, "conf"), { recursive: true });
  for (const [path, text] of Object.entries({ "conf/application.conf": "application.version=0.0.1\n", ...files })) {
    writeFileSync(join(work, path), text);
  }
  git(work, "add", "-A");
  git(work, "commit", "-q", "-m", "Release v0.0.1");
  const sha = git(work, "rev-parse", "HEAD").stdout.trim();
  git(work, "checkout", "-q", "main");
  return sha;
};

test("a candidate push goes out without the local tests, which its Jenkins build runs, and its branch can be deleted", () => {
  inScratchRepo(({ scratch, work, git, env }) => {
    const sha = releaseCommitOverMain(work, git);
    const branch = "candidate/v0.0.1-rc.1";
    const { JCLAW_SKIP_TESTS: _, ...tested } = env;
    const push = spawnSync("git", ["push", "origin", `${sha}:refs/heads/${branch}`], { cwd: work, env: tested, encoding: "utf8" });
    strictEqual(push.status, 0, push.stderr);
    strictEqual(`${push.stdout}${push.stderr}`.split("\n").find((l) => l.startsWith("[jclaw pre-push]")),
      "[jclaw pre-push] Push only creates branches their Jenkins build tests: nothing to test here.");
    strictEqual(git(scratch, "--git-dir=origin.git", "rev-parse", branch).stdout.trim(), sha);
    strictEqual(git(work, "push", "github", `${sha}:refs/heads/${branch}`).status, 1);
    const another = releaseCommitOverMain(work, git, { "conf/application.conf": "application.version=0.0.1\n# again\n" });
    strictEqual(git(work, "push", "origin", `${another}:refs/heads/${branch}`).status, 1, "a candidate branch never moves");
    strictEqual(git(scratch, "--git-dir=origin.git", "rev-parse", branch).stdout.trim(), sha);
    strictEqual(git(work, "push", "origin", "--delete", branch).status, 0);
    strictEqual(git(scratch, "--git-dir=origin.git", "branch", "--list", branch).stdout.trim(), "");
  });
});

test("main's commit goes to its own branch on origin alone, without the local tests, and that branch can be deleted", () => {
  inScratchRepo(({ scratch, work, git, env }) => {
    const sha = git(work, "rev-parse", "HEAD").stdout.trim();
    const { JCLAW_SKIP_TESTS: _, ...tested } = env;
    const push = spawnSync("git", ["push", "origin", `${sha}:refs/heads/main-build/${sha}`], { cwd: work, env: tested, encoding: "utf8" });
    strictEqual(push.status, 0, push.stderr);
    strictEqual(`${push.stdout}${push.stderr}`.split("\n").find((l) => l.startsWith("[jclaw pre-push]")),
      "[jclaw pre-push] Push only creates branches their Jenkins build tests: nothing to test here.");
    strictEqual(git(work, "push", "github", `${sha}:refs/heads/main-build/${sha}`).status, 1);
    git(work, "checkout", "-q", "-b", "side");
    git(work, "commit", "-q", "--allow-empty", "-m", "not landed");
    const unlanded = git(work, "rev-parse", "HEAD").stdout.trim();
    git(work, "checkout", "-q", "main");
    strictEqual(git(work, "push", "origin", `${unlanded}:refs/heads/main-build/${unlanded}`).status, 1, "a commit not on main");
    strictEqual(git(work, "push", "--force", "origin", `${unlanded}:refs/heads/main-build/${sha}`).status, 1, "a forced move");
    const held = (remote) => git(scratch, `--git-dir=${remote}.git`, "for-each-ref", "--format=%(refname) %(objectname)", "refs/heads/main-build").stdout;
    strictEqual(held("origin"), `refs/heads/main-build/${sha} ${sha}\n`);
    strictEqual(held("github"), "");
    strictEqual(git(work, "push", "origin", `:refs/heads/main-build/${sha}`).status, 0);
    strictEqual(held("origin"), "");
  });
});

test("/deploy's clean-up deletes the Renovate and main-build branches its release contains, and no other", () => {
  const step = readFileSync(join(ROOT, ".claude", "commands", "deploy.md"), "utf8")
    .match(/```bash\n(\s*\/usr\/bin\/git fetch -q origin --prune\n[\s\S]*?)\n\s*```/)[1];
  inScratchRepo(({ scratch, work, git, env }) => {
    const head = () => git(work, "rev-parse", "HEAD").stdout.trim();
    const landed = head();
    git(work, "commit", "-q", "--allow-empty", "-m", "Release v0.0.1");
    const release = head();
    git(work, "commit", "-q", "--allow-empty", "-m", "feat: after the release");
    const later = head();
    const origin = (...args) => git(scratch, "--git-dir=origin.git", ...args);
    origin("fetch", "-q", work, "main:main");
    const branches = { "feature": landed, [`main-build/${landed}`]: landed, [`main-build/${later}`]: later,
      "renovate/pending": later, "renovate/shipped": landed };
    for (const [name, sha] of Object.entries(branches)) origin("branch", name, sha);
    const held = () => origin("for-each-ref", "--format=%(refname:short)", "refs/heads").stdout.trim().split("\n").sort();
    deepStrictEqual(held(), [...Object.keys(branches), "main"].sort());

    const command = step.replaceAll("<REL>", release);
    strictEqual(commandVerdict(command, ctx()), null);
    const run = spawnSync("bash", ["-c", command], { cwd: work, env, encoding: "utf8" });
    strictEqual(run.status, 0, run.stderr);
    deepStrictEqual(held(), ["feature", "main", `main-build/${later}`, "renovate/pending"]);
  });
});

test("through git itself, a candidate that is main's own commit, or carries more than the version bump, is refused", () => {
  inScratchRepo(({ scratch, work, git }) => {
    const head = git(work, "rev-parse", "HEAD").stdout.trim();
    const mainsOwn = git(work, "push", "origin", `${head}:refs/heads/candidate/v0.0.1-rc.1`);
    strictEqual(mainsOwn.status, 1);
    strictEqual(mainsOwn.stderr.split("\n")[0], `[jclaw pre-push] Refused refs/heads/candidate/v0.0.1-rc.1: ${REASONS.push}`);
    const widened = releaseCommitOverMain(work, git, { "bin/extra.mjs": "export {};\n" });
    strictEqual(git(work, "push", "origin", `${widened}:refs/heads/candidate/v0.0.1-rc.1`).status, 1);
    const bumped = releaseCommitOverMain(work, git);
    const misnamed = git(work, "push", "origin", `${bumped}:refs/heads/candidate/v0.0.2-rc.1`);
    strictEqual(misnamed.stderr.split("\n")[0], `[jclaw pre-push] Refused refs/heads/candidate/v0.0.2-rc.1: ${REASONS.push}`);
    strictEqual(git(work, "push", "origin", `${bumped}:refs/heads/candidate/${bumped.slice(0, 12)}`).status, 1);
    strictEqual(git(scratch, "--git-dir=origin.git", "branch", "--list", "candidate/*").stdout.trim(), "");
  });
});

test("through git itself, a candidate may also carry the regenerated THIRD-PARTY-NOTICES.md, and nothing more", () => {
  inScratchRepo(({ scratch, work, git }) => {
    const pushed = () => git(scratch, "--git-dir=origin.git", "branch", "--list", "candidate/*").stdout.trim();
    const notices = { "THIRD-PARTY-NOTICES.md": "# Third-party notices\n\n| acp | 0.81.0 |\n" };
    const withNotices = releaseCommitOverMain(work, git, notices);
    strictEqual(git(work, "push", "origin", `${withNotices}:refs/heads/candidate/v0.0.1-rc.1`).status, 0);
    strictEqual(pushed(), "candidate/v0.0.1-rc.1");

    const withAnotherDoc = releaseCommitOverMain(work, git, { ...notices, "README.md": "# JClaw\n" });
    const another = git(work, "push", "origin", `${withAnotherDoc}:refs/heads/candidate/v0.0.1-rc.2`);
    strictEqual(another.stderr.split("\n")[0], `[jclaw pre-push] Refused refs/heads/candidate/v0.0.1-rc.2: ${REASONS.push}`);

    mkdirSync(join(work, "conf"), { recursive: true });
    writeFileSync(join(work, "conf/application.conf"), "application.version=0.0.1\n");
    git(work, "add", "-A");
    git(work, "commit", "-q", "-m", "chore: version 0.0.1 on main");
    const noticesAlone = releaseCommitOverMain(work, git, notices);
    strictEqual(git(work, "push", "origin", `${noticesAlone}:refs/heads/candidate/v0.0.1-rc.3`).status, 1,
      "without the version bump it is no release commit");
    strictEqual(pushed(), "candidate/v0.0.1-rc.1");
  });
});

test("a commit landing between /deploy's two pushes neither blocks the release nor goes out with it", () => {
  inScratchRepo(({ scratch, work, git, env }) => {
    const tip = (remote) => git(scratch, `--git-dir=${remote}.git`, "rev-parse", "main").stdout.trim();
    git(work, "commit", "-q", "--allow-empty", "-m", "Release v0.0.1");
    const release = git(work, "rev-parse", "HEAD").stdout.trim();
    strictEqual(git(work, "push", "origin", `${release}:refs/heads/main`).status, 0);

    git(work, "commit", "-q", "--allow-empty", "-m", "feat: a peer session's work");

    strictEqual(git(work, "push", "github", "HEAD").status, 1);
    strictEqual(git(work, "push", "github", `${release}:refs/heads/main`).status, 0);
    strictEqual(tip("origin"), release);
    strictEqual(tip("github"), release);

    // The second push pays nothing for the first's tests, though HEAD has moved past what they tested.
    const gitDir = git(work, "rev-parse", "--absolute-git-dir").stdout.trim();
    writeFileSync(join(gitDir, "jclaw-last-tested-sha"), `${release}\n`);
    const { JCLAW_SKIP_TESTS: _, ...tested } = env;
    git(scratch, "--git-dir=github.git", "update-ref", "-d", "refs/heads/main");
    const again = spawnSync("git", ["push", "github", `${release}:refs/heads/main`], { cwd: work, env: tested, encoding: "utf8" });
    strictEqual(again.status, 0, again.stderr);
    strictEqual(`${again.stdout}${again.stderr}`.includes(`${release} already tested`), true, again.stdout);

    git(work, "checkout", "-q", "-b", "side");
    git(work, "commit", "-q", "--allow-empty", "-m", "Release v0.0.9");
    const offMain = git(work, "rev-parse", "HEAD").stdout.trim();
    git(work, "checkout", "-q", "main");
    strictEqual(git(work, "push", "origin", `${offMain}:refs/heads/main`).status, 1);
  });
});

test("pre-push vouches only for what it tested, whatever the refs say", () => {
  inScratchRepo(({ work, git, env }) => {
    const { JCLAW_SKIP_TESTS: _, ...tested } = env;
    const push = (...args) => spawnSync("git", ["push", ...args], { cwd: work, env: tested, encoding: "utf8" });
    const gitDir = git(work, "rev-parse", "--absolute-git-dir").stdout.trim();
    const cache = join(gitDir, "jclaw-last-tested-sha");

    git(work, "commit", "-q", "--allow-empty", "-m", "Release v0.0.1");
    const release = git(work, "rev-parse", "HEAD").stdout.trim();
    git(work, "commit", "-q", "--allow-empty", "-m", "feat: a peer session's work");

    // Never tested, and the hook can test only HEAD: it must refuse, and record nothing.
    const moved = push("origin", `${release}:refs/heads/main`);
    strictEqual(moved.status, 1);
    strictEqual(moved.stderr.includes("HEAD has moved past"), true, moved.stderr);
    strictEqual(existsSync(cache), false);

    // A tag listed after main must not lend main its tested commit.
    git(work, "commit", "-q", "--allow-empty", "-m", "Release v0.0.2");
    git(work, "tag", "v0.0.1", release);
    writeFileSync(cache, `${release}\n`);
    const both = push("origin", "refs/heads/main", "refs/tags/v0.0.1");
    strictEqual(both.status === 0, false, "main was pushed on the tag's cached commit");
    strictEqual(`${both.stdout}${both.stderr}`.includes("already tested"), false, both.stdout);
  });
});

test("a release commit cannot roll main back, even forced", () => {
  inScratchRepo(({ scratch, work, git }) => {
    const tip = () => git(scratch, "--git-dir=origin.git", "rev-parse", "main").stdout.trim();
    git(work, "commit", "-q", "--allow-empty", "-m", "Release v0.0.1");
    const older = git(work, "rev-parse", "HEAD").stdout.trim();
    git(work, "commit", "-q", "--allow-empty", "-m", "Release v0.0.2");
    const newer = git(work, "rev-parse", "HEAD").stdout.trim();
    strictEqual(git(work, "push", "origin", `${newer}:refs/heads/main`).status, 0);

    const forced = git(work, "push", "--force", "origin", `${older}:refs/heads/main`);
    strictEqual(forced.status, 1);
    strictEqual(forced.stderr.split("\n")[0], `[jclaw pre-push] Refused refs/heads/main: ${REASONS.push}`);
    strictEqual(tip(), newer);

    // A remote tip this clone has never seen cannot be shown to be an ancestor, so it is refused too.
    git(scratch, "--git-dir=origin.git", "commit-tree", "-m", "from elsewhere", `${newer}^{tree}`);
    const elsewhere = git(scratch, "--git-dir=origin.git", "commit-tree", "-m", "from elsewhere", `${newer}^{tree}`).stdout.trim();
    git(scratch, "--git-dir=origin.git", "update-ref", "refs/heads/main", elsewhere);
    strictEqual(git(work, "push", "--force", "origin", `${newer}:refs/heads/main`).status, 1);
    strictEqual(tip(), elsewhere);
  });
});
