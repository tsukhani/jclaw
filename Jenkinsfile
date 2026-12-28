// Prelude for the Publish Dev Container stage, the one stage that builds an
// image and pushes it to GHCR. Must be called from inside a withCredentials
// block that binds GH_TOKEN.
def dockerPrelude() {
    sh 'echo "$GH_TOKEN" | docker login ghcr.io -u tsukhani --password-stdin'
    qemuPrelude()
    sh 'docker buildx create --use --name jclaw-builder --driver docker-container 2>/dev/null || docker buildx use jclaw-builder'
}

def qemuPrelude() {
    sh '''
        # Register QEMU user-mode emulation via binfmt_misc on the Jenkins
        # host so BuildKit can run arm64 binaries (e.g. the arm64 runtime
        # stage's apt-get) during the cross-arch build. Docker Engine updates
        # periodically invalidate these registrations, which surfaces as
        #   .buildkit_qemu_emulator: /bin/sh: Invalid ELF image for this architecture
        # during arm64 RUN steps. tonistiigi/binfmt --install all is idempotent
        # (~2s when registrations are fresh, ~5-10s when they need rebuilding),
        # so it's safe to run every build. Scoping to 'all' covers amd64,
        # arm64, riscv64, and the less-common platforms; trim if you want to
        # lock down the allowed target set.
        docker run --privileged --rm tonistiigi/binfmt --install all
    '''
}

// The registry a candidate's image waits in until its release copies it to GHCR (JF-449): a container on this host,
// published on 127.0.0.1 alone, so nothing off the host can pull an unreleased image, and its storage is this disk
// rather than GHCR's quota for private packages. The builder that pushes to it runs on the host network to reach
// it, over the plain HTTP a localhost registry serves. Every step is idempotent, so each build that needs it calls it.
def candidateRegistry() {
    sh '''
        if ! docker inspect jclaw-candidate-registry > /dev/null 2>&1; then
            docker run -d --name jclaw-candidate-registry --restart unless-stopped \
                -p 127.0.0.1:5000:5000 -e REGISTRY_STORAGE_DELETE_ENABLED=true \
                -v jclaw-candidate-registry:/var/lib/registry \
                registry:3.0.0@sha256:6c5666b861f3505b116bb9aa9b25175e71210414bd010d92035ff64018f9457e > /dev/null
        fi
        docker start jclaw-candidate-registry > /dev/null
        for i in $(seq 1 30); do curl -fsS -o /dev/null http://127.0.0.1:5000/v2/ && break; sleep 1; done
        if ! docker buildx inspect jclaw-candidate-builder > /dev/null 2>&1; then
            config=$(mktemp)
            printf '[registry."localhost:5000"]\\n  http = true\\n' > "$config"
            docker buildx create --name jclaw-candidate-builder --driver docker-container \
                --driver-opt network=host --buildkitd-config "$config" > /dev/null
            rm -f "$config"
        fi
    '''
}

// The number of Sonar issues open on the project (OPEN or CONFIRMED), each one named in the log. The operator's rule
// is no GitHub Release while any is open, so a candidate must leave none and the Release stage refuses while one is
// (JF-441). Accepted issues and false positives are resolved, so they do not count. Call it once the analysis it
// judges has been processed: waitForQualityGate waits for that.
// Its token and host are those of the "SonarQube" server Jenkins is configured with. envOnly injects SONAR_HOST_URL
// without looking for an analysis's report-task.txt, which a plain withSonarQubeEnv warns about when, as here, none
// ran (JF-465). The host comes from Jenkins, never this public file (JF-1391).
def sonarOpenIssues() {
    def open = 0
    withSonarQubeEnv(installationName: 'SonarQube', envOnly: true) {
        withCredentials([string(credentialsId: 'Sonar', variable: 'SONAR_TOKEN')]) {
            open = Integer.parseInt(sh(returnStdout: true, script: '''
                set +x
                body=$(curl -fsS -u "$SONAR_TOKEN:" \
                    "${SONAR_HOST_URL%/}/api/issues/search?componentKeys=abundent:jclaw&issueStatuses=OPEN,CONFIRMED&ps=100")
                printf '%s' "$body" | jq -r '.issues[] | "  \\(.rule) \\(.component | sub("^abundent:jclaw:"; "")):\\(.line // "-") \\(.message)"' >&2
                printf '%s' "$body" | jq -er '.paging.total'
            ''').trim())
        }
    }
    return open
}

// Pins Sonar's new-code period to the last release's analysis. By default Sonar counts new code from the newest analysis
// of another version, which between releases is a build of main, so a candidate would be judged only on what landed
// after that build (JF-1620).
def pinNewCodeToLastRelease() {
    withSonarQubeEnv(installationName: 'SonarQube', envOnly: true) {
        withCredentials([string(credentialsId: 'Sonar', variable: 'SONAR_TOKEN')]) {
            sh '''
                set +x
                release=$(git log -1 --format=%H -E --grep='^Release v[0-9]+[.][0-9]+[.][0-9]+$')
                api="${SONAR_HOST_URL%/}/api"
                analyses=$(curl -fsS -u "$SONAR_TOKEN:" "$api/project_analyses/search?project=abundent:jclaw&ps=500")
                if ! key=$(printf '%s' "$analyses" | jq -er --arg release "$release" 'first(.analyses[] | select(.revision == $release)).key'); then
                    echo "Sonar holds no analysis of the last release, commit $release, to count new code from." >&2
                    exit 1
                fi
                curl -fsS -u "$SONAR_TOKEN:" -X POST "$api/new_code_periods/set" -d project=abundent:jclaw -d branch=main \
                    -d type=SPECIFIC_ANALYSIS -d "value=$key"
                echo "New code counts from the last release, commit $release."
            '''
        }
    }
}

// The project's dashboard on the "SonarQube" server Jenkins is configured with.
def sonarDashboardUrl() {
    def url = ''
    withSonarQubeEnv(installationName: 'SonarQube', envOnly: true) {
        url = env.SONAR_HOST_URL.replaceAll('/+$', '') + '/dashboard?id=abundent%3Ajclaw'
    }
    return url
}

pipeline {
    agent any

    options {
        buildDiscarder(logRotator(
            // bin/flaky-report.mjs looks for a test that fails now and then over the last 50 builds (JF-966).
            numToKeepStr: '60',
            artifactNumToKeepStr: '5'
        ))
        // Ceiling, not a target: the longest legitimate run is a candidate,
        // the whole suite and then an image whose arm64 runtime stage runs
        // apt under QEMU emulation. Without this a hung test run or a
        // wedged BuildKit step pins an executor indefinitely.
        timeout(time: 120, unit: 'MINUTES')
        // Overlapping builds would share the jclaw-builder buildx instance,
        // ~/.gradle and any live Gradle daemon, and two suites would share
        // the host's cores and memory.
        disableConcurrentBuilds()
        // JClaw-candidate and JClaw-main run this Jenkinsfile too, and disableConcurrentBuilds holds within one job
        // only, so all three take this lock (Lockable Resources plugin) for the reasons above (JF-453, JF-1620).
        lock(resource: 'jclaw-build')
        // Requires the Timestamper plugin. Purely diagnostic — drop this line
        // if the plugin isn't installed on the controller.
        timestamps()
    }

    parameters {
        booleanParam(name: 'RELEASE', defaultValue: false, description: 'Check to create a GitHub Release from this build')
        string(name: 'CANDIDATE', defaultValue: '', description: 'A release commit /release-check pushed to candidate/v<version>-rc.<N>: JClaw-candidate tests, analyses and packages it as the version it carries, and releases nothing (JF-441, JF-448, JF-453)')
        string(name: 'CANDIDATE_BRANCH', defaultValue: '', description: 'candidate/v<version>-rc.<N>: the branch JClaw-candidate checks out and names its build after, which /release-check sets with CANDIDATE (JF-453, JF-471)')
        string(name: 'MAIN_BUILD', defaultValue: '', description: 'A commit on main bin/main-build.mjs pushed to main-build/<sha>: JClaw-main tests and analyses it between releases, and packages nothing (JF-1620)')
        booleanParam(name: 'PUBLISH_DEVCONTAINER', defaultValue: false, description: 'Check to build and push .devcontainer/Dockerfile to ghcr.io/tsukhani/jclaw-devcontainer (independent of RELEASE; rerun only when .devcontainer/ changes)')
    }

    tools {
        jdk 'JDK25'
        // node-26 to match Dockerfile and .devcontainer/Dockerfile (NodeSource
        // setup_26.x), so the SPA in the Release zip and the SPA in the GHCR image
        // come from the same Node major. Requires a node-26 tool in Manage Jenkins
        // → Tools → NodeJS; naming one the controller does not have fails the
        // build at checkout, before any stage runs.
        //
        // Node 25+ needs no pipeline-side workaround: vitest.config.ts sets
        // --no-webstorage itself, gated on the running major (Node 24 rejects the
        // flag), so this line can move back to node-24 without any other edit.
        nodejs 'node-26'
    }

    environment {
        PLAY_HOME = '/opt/play1'
        // A candidate's image waits here, on this host alone, until its release copies it by digest (JF-449).
        CANDIDATE_IMAGE = 'localhost:5000/jclaw-candidate'
        // PNPM_HOME on PATH: get.pnpm.io's installer appends to a shell rc, and
        // every `sh` step here is a fresh non-login shell that never reads one.
        // Without this the Setup stage installs pnpm and the next step cannot
        // find it. Set to the installer's default rather than overridden, so
        // pnpm's content-addressed store still lands outside the workspace and
        // survives post{cleanup{cleanWs}} — see the store note in Setup.
        //
        // The entry must be $PNPM_HOME/bin, not $PNPM_HOME. pnpm 12 installs the
        // executable one level down and prints that path itself ("export
        // PATH=\"$PNPM_HOME/bin:$PATH\""); pnpm 11 was reachable from the parent,
        // which is what makes the wrong one look plausible. The bare directory is
        // kept after it so an older pnpm on an agent still resolves.
        PNPM_HOME = "${env.HOME}/.local/share/pnpm"
        PATH = "${PLAY_HOME}:${env.HOME}/.local/share/pnpm/bin:${env.HOME}/.local/share/pnpm:${env.PATH}"
        // GRADLE_OPTS: applied to every Gradle launcher invocation in this
        // pipeline. Two things worth carrying:
        //   -Dorg.gradle.vfs.watch=false — suppresses the "Already watching
        //     path: <workspace>" warning that Gradle's VFS subsystem emits on
        //     this agent's workspace layout. CI gets nothing from file
        //     watching since every build runs against a fresh checkout.
        //   -Xmx2g -XX:MaxMetaspaceSize=512m — sizes the launcher (gradlew
        //     client) JVM to EXACTLY match org.gradle.jvmargs in
        //     gradle.properties. Gradle compares the launcher's full JVM-arg
        //     set against that property and forks a single-use daemon on ANY
        //     difference ("To honour the JVM settings for this build a
        //     single-use Daemon process will be forked"). Carrying -Xmx2g
        //     alone still mismatched on the metaspace flag, so the fork
        //     happened anyway; matching both saves a JVM start per Gradle
        //     invocation. It also makes -Dorg.gradle.daemon=false genuinely
        //     run in-process rather than fork, which is what lets the Package
        //     stage's Gradle see pnpm on PATH.
        GRADLE_OPTS = '-Dorg.gradle.vfs.watch=false -Xmx2g -XX:MaxMetaspaceSize=512m'
    }

    stages {
        stage('Setup') {
            steps {
                // A candidate builds in JClaw-candidate, whose SCM checks out the candidate's own branch: the Bitbucket
                // plugin posts a build's status on the commit its SCM checked out, and JClaw's webhook polls against
                // its last successful build's checkouts, which must stay main's (JF-453).
                script {
                    if (params.CANDIDATE) {
                        if (env.JOB_NAME != 'JClaw-candidate') {
                            error("A candidate builds in JClaw-candidate, not ${env.JOB_NAME}: start that job with CANDIDATE and CANDIDATE_BRANCH.")
                        }
                        if (params.RELEASE || params.PUBLISH_DEVCONTAINER || params.MAIN_BUILD) {
                            error('A candidate build tests and analyses only: untick RELEASE and PUBLISH_DEVCONTAINER, and leave MAIN_BUILD empty.')
                        }
                        if (!params.CANDIDATE.matches('[0-9a-f]{40}')) {
                            error("CANDIDATE is a full commit sha, not '${params.CANDIDATE}'.")
                        }
                        def branch = params.CANDIDATE_BRANCH
                        if (!branch.matches('candidate/v\\d+\\.\\d+\\.\\d+-rc\\.[1-9]\\d*')) {
                            error("CANDIDATE_BRANCH is candidate/v<version>-rc.<N>, not '${branch}'.")
                        }
                        def head = sh(returnStdout: true, script: 'git rev-parse HEAD').trim()
                        if (head != params.CANDIDATE) {
                            error("${branch} holds ${head}, not ${params.CANDIDATE}: a candidate branch is created once and never moved.")
                        }
                    } else if (env.JOB_NAME == 'JClaw-candidate') {
                        error('JClaw-candidate builds only /release-check candidates: start it with CANDIDATE and CANDIDATE_BRANCH.')
                    } else if (params.MAIN_BUILD) {
                        if (env.JOB_NAME != 'JClaw-main') {
                            error("A commit on main builds between releases in JClaw-main, not ${env.JOB_NAME}: start that job with MAIN_BUILD.")
                        }
                        if (params.RELEASE || params.PUBLISH_DEVCONTAINER) {
                            error('A build of main tests and analyses only: untick RELEASE and PUBLISH_DEVCONTAINER.')
                        }
                        if (!params.MAIN_BUILD.matches('[0-9a-f]{40}')) {
                            error("MAIN_BUILD is a full commit sha, not '${params.MAIN_BUILD}'.")
                        }
                        def head = sh(returnStdout: true, script: 'git rev-parse HEAD').trim()
                        if (head != params.MAIN_BUILD) {
                            error("main-build/${params.MAIN_BUILD} holds ${head}: that branch is named for its commit and never moved.")
                        }
                        currentBuild.displayName = "main ${head.substring(0, 12)}"
                    } else if (env.JOB_NAME == 'JClaw-main') {
                        error('JClaw-main builds only commits on main: ./jclaw.sh land starts it with MAIN_BUILD.')
                    }
                }
                sh 'java -version'
                sh 'play version || echo "Play not found at ${PLAY_HOME}"'
                // pnpm is installed here rather than resolved through corepack:
                // corepack cannot launch pnpm 12 (per-platform native binary, no
                // bin/pnpm.cjs), and Node 25+ does not ship corepack at all. The
                // installer is version-agnostic — pnpm then reads
                // frontend/package.json's `packageManager` field and switches to
                // the pinned version itself, so bumping the pin still needs no
                // parallel edit here.
                //
                // The integrity gate moved with it. pnpm records its own
                // per-platform releases in frontend/pnpm-lock.yaml and refuses to
                // run one whose bytes do not match a published, signed npm
                // release, so `pnpm install --frozen-lockfile` below both installs
                // dependencies and validates the package manager itself.
                //
                // pnpm 12 is verified green on Node 24 and Node 26 alike, and
                // vitest.config.ts gates its Node 25+ webstorage workaround on the
                // running major, so the agent's Node version is not this stage's
                // concern either way.
                //
                // Deliberately NO PNPM_HOME override. pnpm resolves its
                // content-addressed store to $PNPM_HOME/store whenever that var
                // is set, so the previous ${WORKSPACE}/.pnpm-store value put the
                // store INSIDE the workspace — where post{cleanup{cleanWs}}
                // deleted it after every build, forcing a full re-download of
                // the dependency graph from the registry on the next one.
                // Unset, the store lands at ~/.local/share/pnpm/store and
                // survives across builds. Tradeoff: store and workspace may now
                // sit on different filesystems, in which case pnpm copies
                // instead of hardlinking — far cheaper than re-fetching.
                sh 'curl -fsSL https://get.pnpm.io/install.sh | SHELL=/bin/bash sh -'
                dir('frontend') {
                    sh 'pnpm install --frozen-lockfile'
                }

                // Read application.version once. The Sonar and Release stages
                // both need it and previously ran their own identical grep,
                // which meant two places to keep in sync with the key name.
                script {
                    env.APP_VERSION = sh(
                        script: "grep '^application.version=' conf/application.conf | cut -d= -f2",
                        returnStdout: true
                    ).trim()
                    env.BUILD_COMMIT = sh(script: 'git rev-parse HEAD', returnStdout: true).trim()
                    // The branch is the label's one source, so a build and its branch never disagree (JF-471). A
                    // label only: lookups read the commit from the `tested <sha>` record, and the artifact reports
                    // the plain version (JF-465).
                    if (params.CANDIDATE) {
                        def label = params.CANDIDATE_BRANCH.substring('candidate/'.length())
                        if (!label.startsWith("v${env.APP_VERSION}-rc.".toString())) {
                            error("${params.CANDIDATE_BRANCH} names another version than the ${env.APP_VERSION} its commit carries.")
                        }
                        currentBuild.displayName = label
                    }
                    // A RELEASE build of a commit that already passed the whole
                    // suite skips Test and Sonar: it publishes its candidate's
                    // files, and the rerun let a flaky test fail the release
                    // of a commit whose own build had passed (build 1372). The
                    // record is the description post { success } writes.
                    def tested = "tested ${env.BUILD_COMMIT}".toString()
                    def releaseOfTested = params.RELEASE && currentBuild.previousSuccessfulBuild?.description == tested
                    // /deploy's push of the release commit a green candidate build tested: that build ran the whole
                    // suite and Sonar on this very commit, so this one skips them (JF-441, JF-448). Only a candidate
                    // build counts, as in bin/candidate-vouch.mjs: an earlier push build of the commit may itself have
                    // skipped its tests on a candidate's word.
                    env.TESTED_CANDIDATE = ''
                    if (!params.RELEASE && !params.CANDIDATE && !params.MAIN_BUILD) {
                        // Candidates build in another job, whose builds the sandbox cannot walk, so their records are
                        // read on this host (bin/candidate-builds.mjs prints "<job> <number>", or nothing).
                        def found = sh(returnStdout: true,
                                       script: "node bin/candidate-builds.mjs green ${env.BUILD_COMMIT} || true").trim()
                        if (found) {
                            def (job, number) = found.tokenize(' ')
                            env.TESTED_CANDIDATE = "${job} #${number}".toString()
                        }
                    }
                    env.ALREADY_TESTED = (releaseOfTested || env.TESTED_CANDIDATE) ? 'true' : 'false'
                }
                echo "application.version = ${env.APP_VERSION}"
                script {
                    if (env.ALREADY_TESTED == 'true') {
                        if (env.TESTED_CANDIDATE) {
                            echo "Commit ${env.BUILD_COMMIT} is the release commit candidate build ${env.TESTED_CANDIDATE} " +
                                 "passed whole, Sonar included: skipping Test and Sonar Analysis"
                        } else {
                            echo "Commit ${env.BUILD_COMMIT} already passed the whole suite: skipping Test and Sonar Analysis"
                        }
                        // The Sonar plugin badges only a build that ran the analysis, so give this one the same
                        // badge (Badge plugin). Its tooltip is escaped twice, so it must hold no apostrophe.
                        def sonarDashboard = sonarDashboardUrl()
                        addBadge(icon: '/plugin/sonar/images/SonarQube_Mark.png', link: sonarDashboard, target: '_blank',
                                 text: env.TESTED_CANDIDATE ? 'Analyzed by SonarQube in the candidate build of this commit'
                                                            : 'Analyzed by SonarQube in the push build of this commit')
                        echo "Sonar result for this commit: ${sonarDashboard}"
                    }
                }
                // A release is cut only from the version's signed tag, which
                // /deploy pushes once the release commit's build has passed.
                // RELEASE ticked straight after a deploy queues behind that
                // build, so the tag can still be minutes away: wait up to 20
                // minutes, then refuse before building anything, saying how
                // to tag by hand when the deploy session is gone.
                script {
                    if (params.RELEASE) {
                        sh '''
                            set +x
                            tag="v${APP_VERSION}"
                            url=https://github.com/tsukhani/jclaw.git
                            attempt=0
                            while :; do
                                refs=$(git ls-remote --tags "$url" "refs/tags/$tag" "refs/tags/$tag^{}" || true)
                                [ -n "$refs" ] && break
                                attempt=$((attempt + 1))
                                if [ "$attempt" -gt 40 ]; then
                                    echo "$tag is not on GitHub after 20 minutes. /deploy pushes the version's signed tag once"
                                    echo "the release commit's build has passed. If that build passed and the deploy session"
                                    echo "has ended, tag the release commit yourself and run this build again:"
                                    echo "  git tag -s $tag -m 'Release $tag' $BUILD_COMMIT"
                                    echo "  git push origin refs/tags/$tag"
                                    echo "  git push github refs/tags/$tag"
                                    exit 1
                                fi
                                [ "$attempt" -eq 1 ] && echo "Waiting up to 20 minutes for $tag on GitHub..."
                                sleep 30
                            done
                            peeled=$(printf '%s\\n' "$refs" | awk -v r="refs/tags/$tag^{}" '$2 == r { print $1 }')
                            if [ -z "$peeled" ]; then
                                echo "$tag on GitHub is not an annotated tag; /deploy pushes a signed one. Not releasing."
                                exit 1
                            fi
                            if [ "$peeled" != "$BUILD_COMMIT" ]; then
                                echo "$tag on GitHub is commit $peeled, not this build's $BUILD_COMMIT. Not releasing."
                                exit 1
                            fi
                            echo "$tag on GitHub is this build's commit."
                        '''
                    }
                }
            }
        }

        stage('Build') {
            // A failed backend precompile means nothing downstream can run, so
            // aborting the sibling SPA build immediately frees the agent instead
            // of burning a full Nuxt production build for a result no one will
            // read. Deliberately NOT applied to the Test stage's parallel —
            // there you want both results even when one side is red.
            //
            // failFast is a directive of the stage that CONTAINS the parallel,
            // a sibling of the parallel block. Putting it inside `parallel {}`
            // fails the Declarative parser with "Expected a stage", because
            // only stage entries are legal there.
            failFast true
            parallel {
                stage('Backend') {
                    steps {
                        // PF-90: Gradle handles dependency resolution natively;
                        // no more `play deps --sync` step. `play precompile`
                        // resolves transitively as needed.
                        sh 'play precompile'
                        // Eval dataset gate (JCLAW-875). EvalSuiteConformanceTest
                        // covers the same validation in the test suite, but
                        // running it here fails a malformed suite in seconds
                        // instead of after the full suite — and exercises the
                        // operator-facing CLI, which is how command rot is caught.
                        // Cheap: it runs from the classes compileJava produced for
                        // precompile, so its own compileJava is up to date.
                        sh './jclaw.sh evals'
                    }
                }
                stage('Frontend') {
                    steps {
                        dir('frontend') {
                            sh 'npx nuxi generate'
                        }
                    }
                }
            }
        }

        stage('Test') {
            when {
                expression { env.ALREADY_TESTED != 'true' }
            }
            parallel {
                stage('Backend') {
                    steps {
                        // Gradle's test task, the fork's JUnit Platform runner
                        // (PF-230, JF-12), in 12 JVMs rather than the build's
                        // default 6: timing replays on this host (2026-12-09)
                        // took 351 s at 6, 220 s at 12 and 190 s at 16, where
                        // the host, shared with other services, averaged a
                        // load of 21 on its 24 cores. --rerun so a reused
                        // workspace can never skip it as up to date.
                        sh './gradlew test --rerun -PtestJvms=12'
                        // Convert the JaCoCo binary exec dump that the test
                        // JVMs wrote (via %test.javaagent.path=bin/jacocoagent.jar
                        // in conf/application.conf; each appends to it under a
                        // file lock) into the XML format Sonar expects at
                        // sonar.coverage.jacoco.xmlReportPaths. Runs after the
                        // test task so every JVM has exited and flushed its
                        // data; --classfiles points at precompiled/java from
                        // the Build stage, not tmp/classes, so the report
                        // matches what Sonar's binaries path sees.
                        //
                        // That works because playPrecompile runs with
                        // playId="test" (Play1Plugin.kt:225) — so precompiled/
                        // and the tmp/classes the test JVMs actually loaded are
                        // both Play test-mode-enhanced and carry matching
                        // class IDs. JaCoCo matches execution data to classes
                        // by a bytecode CRC and SILENTLY DROPS classes whose
                        // IDs don't match, producing a report that renders fine
                        // but understates coverage. If that invariant ever
                        // breaks, this step's output says so — grep the build
                        // log for "does not match".
                        //
                        // Pointing --classfiles at build/classes/java/main
                        // instead would be wrong: that is unenhanced javac
                        // output, so nothing would match at all.
                        sh 'java -jar bin/jacococli.jar report jacoco.exec --classfiles precompiled/java --sourcefiles app --xml jacoco.xml'
                    }
                    post {
                        always {
                            // One report per class. Not allowEmptyResults: a
                            // run that wrote none must not read as green.
                            junit testResults: 'build/test-results/test/*.xml'
                        }
                        failure {
                            // Which test JVM ran each class, and the host's load as it ended (JF-767): what a test
                            // that fails only here depends on, kept before this build's cleanup wipes the workspace.
                            archiveArtifacts artifacts: 'logs/test-class-placement.tsv', allowEmptyArchive: true
                        }
                    }
                }
                stage('Frontend') {
                    steps {
                        dir('frontend') {
                            // --coverage activates vitest.config.ts's
                            // coverage.provider=v8 + reporter=[text, lcov, html]
                            // so frontend/coverage/lcov.info exists by the
                            // time the Sonar stage runs and can be picked up
                            // via sonar.javascript.lcov.reportPaths. No `--`
                            // separator: `pnpm test -- --coverage` runs the
                            // suite with no coverage.
                            sh 'pnpm test --coverage'
                        }
                    }
                    post {
                        always {
                            // Separate from the backend's build/test-results/ so the two
                            // globs stay disjoint and Sonar's junit path keeps
                            // resolving to the backend results only.
                            junit testResults: 'frontend/test-report/junit.xml',
                                  allowEmptyResults: true
                        }
                    }
                }
            }
        }

        stage('Sonar Analysis') {
            when {
                expression { env.ALREADY_TESTED != 'true' }
            }
            steps {
                // withSonarQubeEnv('SonarQube') injects SONAR_HOST_URL and
                // SONAR_TOKEN (also SONAR_AUTH_TOKEN on older plugin versions)
                // from the server configured in Manage Jenkins → System →
                // SonarQube servers (label: SonarQube). The org.sonarqube Gradle plugin
                // (declared in build.gradle.kts) reads those env vars
                // automatically — no `tool 'Sonar'` reference needed because
                // the plugin downloads the scanner engine via Maven on first
                // use and caches it under ~/.gradle/caches/.
                //
                // projectVersion is passed dynamically so each analysis run is
                // tagged with the actual application.version being analyzed,
                // keeping Sonar's history aligned with the release stream.
                //
                // Scanner submission is wrapped in catchError so a scanner
                // crash, a Sonar-server outage, or a transient network blip
                // marks the stage UNSTABLE (yellow) without aborting the
                // build — we don't want infrastructure flakes to block
                // releases. Same pattern used by the 'Cleanup Old Releases'
                // stage below.
                //
                // The quality-gate check (waitForQualityGate) stays OUTSIDE
                // that catchError on purpose (JCLAW-306): once analysis has
                // landed in Sonar, a Failed gate is a real signal about new
                // code quality and SHOULD fail the build, which a catchError
                // around it would turn into UNSTABLE. The step only reports
                // the gate's status: its own abort names no issue, so a status
                // other than OK lists the open issues before error() fails the
                // build (JF-1586).
                // Timeout caps the polling wait at 5 minutes so a server hang
                // doesn't pin the executor indefinitely.
                //
                // But the gate is only reachable when analysis actually ran.
                // waitForQualityGate reads the analysis task id that the
                // scanner writes into the build context; if the scanner failed,
                // it throws "There is no SonarQube analysis in the current
                // build context" and aborts the build — defeating the whole
                // point of the catchError above. The `analysed` latch keeps the
                // gate binding when it can be evaluated and skips it (leaving
                // the stage UNSTABLE) when it can't.
                script {
                    // A name of its own, so a build of main never takes a release's version mark from its analysis.
                    def analysedAs = params.MAIN_BUILD ? 'main' : "v${env.APP_VERSION}"
                    if (params.MAIN_BUILD) {
                        pinNewCodeToLastRelease()
                    }
                    def analysed = false
                    catchError(buildResult: 'SUCCESS', stageResult: 'UNSTABLE') {
                        withSonarQubeEnv('SonarQube') {
                            sh "./gradlew sonar -Dsonar.projectVersion=${analysedAs}"
                        }
                        analysed = true
                    }
                    if (params.CANDIDATE && !analysed) {
                        error("Sonar analysis did not complete for candidate ${params.CANDIDATE}, so it is not verified: run it again.")
                    }
                    if (params.MAIN_BUILD && !analysed) {
                        error("Sonar analysis did not complete for main at ${params.MAIN_BUILD}, so it is not verified.")
                    }
                    if (analysed) {
                        def gate
                        timeout(time: 5, unit: 'MINUTES') {
                            gate = waitForQualityGate(abortPipeline: false)
                        }
                        if (gate.status != 'OK') {
                            try {
                                def open = sonarOpenIssues()
                                echo "Quality gate ${gate.status} with ${open} open Sonar issue(s), listed above. " +
                                     'A gate also fails on coverage, duplication or a hotspot left to review, which ' +
                                     "that list leaves out: see ${sonarDashboardUrl()}"
                            } catch (e) {
                                // The gate's verdict stands whether or not its issues could be listed.
                                echo "The open Sonar issues could not be listed: ${e.message}"
                            }
                            error("Pipeline aborted due to quality gate failure: ${gate.status}")
                        }
                        // A green gate can still leave open issues, and a version with any open is never released,
                        // so a candidate passes only at 0: the release build then skips Sonar on its word (JF-441).
                        if (params.CANDIDATE) {
                            def open = sonarOpenIssues()
                            if (open > 0) {
                                error("Candidate ${params.CANDIDATE} leaves ${open} open Sonar issue(s), listed above: " +
                                      'fix them in a new candidate, or accept or mark them in Sonar and run this one again.')
                            }
                            echo "Candidate ${params.CANDIDATE}: Sonar shows 0 open issues."
                        }
                        // The same bar as a candidate's, met while the change is still at hand (JF-1620).
                        if (params.MAIN_BUILD) {
                            def open = sonarOpenIssues()
                            if (open > 0) {
                                error("main at ${params.MAIN_BUILD} leaves ${open} open Sonar issue(s), listed above: " +
                                      'fix them on main, or accept or mark them in Sonar.')
                            }
                            echo "main at ${params.MAIN_BUILD}: Sonar shows 0 open issues."
                        }
                    } else {
                        echo 'Sonar analysis did not complete — skipping the quality gate. ' +
                             'Stage is UNSTABLE; new-code quality was NOT verified for this build.'
                    }
                }
            }
        }

        stage('OpenRewrite') {
            when {
                expression { params.MAIN_BUILD }
            }
            steps {
                // A hit, or a run that could not finish, leaves the build green, since /release-check stops on a red one
                // and a conformance check holds up no release (JF-1433): bin/main-build.mjs reads both from this log.
                // The shell's timeout, because the pipeline's would mark the build ABORTED through this catchError.
                catchError(buildResult: 'SUCCESS', stageResult: 'UNSTABLE') {
                    sh 'timeout 15m bin/openrewrite.sh'
                }
            }
        }

        stage('Package') {
            // A candidate packages too: a zip that fails to build or keeps its debug info would otherwise first fail
            // in the release commit's build, after the version is spent. A RELEASE build packages nothing: it
            // publishes its candidate's zips (JF-449). Nor does the push of a release commit a candidate tested, whose
            // zips no release would use (JF-465), nor a build of main between releases (JF-1620).
            when {
                expression { !params.RELEASE && !env.TESTED_CANDIDATE && !params.MAIN_BUILD }
            }
            steps {
                // ONE Gradle invocation, both packaging tasks. This is load-
                // bearing, not style: playDist and playBundle each declare
                // `outputs.upToDateWhen { false }` and depend on playPrecompile,
                // which in turn depends on a Delete task that wipes tmp/ +
                // precompiled/ first (Play1Plugin.kt:211-231). There is no
                // incremental reuse to lean on — the previous shape
                // (`./jclaw.sh dist` then `./gradlew playBundle`, two separate
                // processes) therefore ran a full clean precompile TWICE.
                // Gradle executes each task at most once per invocation, so
                // naming both tasks in one command collapses that to one.
                //
                // The SPA is generated once too: both depend on the shared
                // playFrontendSpa task (PF-169).
                //
                // -Dorg.gradle.daemon=false for exactly the reason ./jclaw.sh
                // dist used it (see do_dist): both tasks probe `pnpm --version`
                // via ExecOperations.exec, which inherits the JVM's
                // frozen-at-startup PATH. A daemon started before pnpm was
                // installed — or by an earlier job — wouldn't have pnpm on PATH
                // and the probe fails. The bare `./gradlew playBundle`
                // this replaces used the daemon and carried that latent flake.
                // Because GRADLE_OPTS now matches org.gradle.jvmargs exactly,
                // this runs in-process and inherits the calling shell's PATH.
                //
                // dist/jclaw.zip        source tree filtered by .gitignore +
                //                       .distignore, plus precompiled/ and
                //                       public/spa/ — but NOT the framework jar,
                //                       framework lib, Gradle-resolved app deps,
                //                       or a runtime launcher. Operators
                //                       unzipping it need a local Java 25 +
                //                       Gradle + Play 1 fork install to assemble
                //                       the runtime classpath.
                // dist/jclaw-bundle.zip the self-contained variant (framework,
                //                       resolved deps, and a `./play` launcher
                //                       baked in, JRE-only at runtime) — the
                //                       same artifact the Dockerfile bakes into
                //                       the GHCR image.
                // Both carry the jclaw/ inner prefix (project.name from
                // settings.gradle.kts).
                // -Pjclaw.stripDebugInfo=true runs the ProGuard debug-strip between
                // playPrecompile and the zip tasks, so both dist and bundle carry
                // precompiled classes with their local-variable name tables removed
                // (build.gradle.kts stripPrecompiledDebugInfo). Off outside this stage.
                sh 'GRADLE_OPTS="$GRADLE_OPTS -Dorg.gradle.daemon=false" ./gradlew playDist playBundle -Pjclaw.stripDebugInfo=true'

                // Preserves the existence check ./jclaw.sh dist used to perform.
                // Neither PlayDistTask nor PlayBundleTask fails if its zip
                // somehow isn't written, and a silently-empty archiveArtifacts
                // is worse than a red build.
                sh 'test -f dist/jclaw.zip && test -f dist/jclaw-bundle.zip'

                // Guard the debug-strip: both zips must ship precompiled classes with
                // no LocalVariableTable (javap-based, bin/verify-debug-stripped.sh). A
                // change that silently disabled -Pjclaw.stripDebugInfo or the
                // stripPrecompiledDebugInfo task would otherwise publish decompilable
                // classes on a green build. Runs before archiveArtifacts so a
                // non-stripped artifact is never archived or released.
                sh 'bin/verify-debug-stripped.sh dist/jclaw-bundle.zip'
                sh 'bin/verify-debug-stripped.sh dist/jclaw.zip'

                // Both zips ride the same archiveArtifacts call, so the bundle
                // falls under the job's artifact retention
                // (artifactNumToKeepStr: '5' in options.buildDiscarder) exactly
                // like the dist — latest builds only, unversioned filenames. A
                // green candidate keeps its build until /deploy finds it
                // superseded, and its release checks its copies against the
                // sums archived here.
                //
                // The component list goes with them (JF-1199). A jar it lacks is named in the log, which /release-check
                // reads, and fails nothing.
                sh 'node bin/sbom.mjs write dist/jclaw-sbom.cdx.json'
                sh 'node bin/sbom.mjs check dist/jclaw-sbom.cdx.json dist/jclaw-bundle.zip dist/jclaw.zip || true'
                sh 'node bin/bom-page.mjs dist/jclaw-sbom.cdx.json dist/jclaw-sbom.html'
                // The cryptography list needs a scanner's image from the network, so a build that cannot make it says
                // so on a `CBOM not made` line and ships without it, never with an earlier build's (JF-1623).
                sh '''
                    rm -f dist/jclaw-cbom.*
                    if node bin/cbom.mjs write dist/jclaw-bundle.zip dist/jclaw-sbom.cdx.json dist/jclaw-cbom.cdx.json; then
                        node bin/bom-page.mjs dist/jclaw-cbom.cdx.json dist/jclaw-cbom.html
                    fi
                '''
                sh '( cd dist && shasum -a 256 jclaw.zip jclaw-bundle.zip jclaw-?bom.* > PACKAGE_SUMS )'
                archiveArtifacts artifacts: 'dist/jclaw.zip, dist/jclaw-bundle.zip, dist/jclaw-?bom.*, dist/PACKAGE_SUMS', fingerprint: true
            }
        }

        stage('Candidate Artifacts') {
            // Side by side, since none reads what another writes: the rehearsals take only dist/jclaw-bundle.zip and work
            // under mktemp on ports from 19400 and 19450, the transcription smoke reads only the checkout and opens no port,
            // and the image builds from a context .dockerignore keeps dist/ out of.
            // No failFast, as on Test: each branch is a verdict of its own (JF-579).
            when {
                expression { params.CANDIDATE }
            }
            parallel {
                stage('Upgrade Rehearsal') {
                    // The test database is created fresh for every run, so nothing else applies a release's schema change to
                    // populated rows: the last published release, seeded with invented data, is upgraded to this candidate's
                    // bundle by that release's own `jclaw.sh upgrade`, and must read the data back unchanged (JF-450).
                    steps {
                        withCredentials([string(credentialsId: 'github-token', variable: 'GH_TOKEN')]) {
                            sh 'bin/upgrade-rehearsal.sh dist/jclaw-bundle.zip'
                        }
                    }
                }

                stage('Large Upgrade Rehearsal') {
                    // A small database hides startup work whose cost grows with history: JF-892's backfill passed the
                    // rehearsal above and rolled back a v1.0.37 install with a large one. This leg upgrades the oldest
                    // release GitHub still lists, holding 400,000 messages, under jclaw.sh's 240 s limit for that start (JF-898).
                    steps {
                        withCredentials([string(credentialsId: 'github-token', variable: 'GH_TOKEN')]) {
                            sh 'bin/upgrade-rehearsal.sh --large dist/jclaw-bundle.zip'
                        }
                    }
                }

                stage('Transcription Smoke') {
                    // Nothing else in a candidate transcribes, so PyAV 19 broke every Linux transcription unseen for three
                    // months (JF-1506): the worker, provisioned from this commit as the speech sidecar provisions it, must
                    // transcribe a clip's key words. uv and the model stay in this agent's caches between builds (JF-1510).
                    steps {
                        sh 'node bin/transcription-smoke.mjs bin/fixtures/speech-smoke.wav'
                    }
                }

                stage('Candidate Image') {
                    // The image a release publishes is this one, by digest: built and booted here, where a failure costs
                    // nothing, rather than built for the first time by the RELEASE build (JF-449).
                    steps {
                        script {
                            qemuPrelude()
                            candidateRegistry()
                            // buildx --push produces both linux/amd64 and
                            // linux/arm64 manifests under a single tag, so
                            // Apple Silicon users can `docker compose up -d`
                            // the native variant without Rosetta translation.
                            // Single-arch `docker build` was the prior shape;
                            // kept in git history for reference if buildx ever
                            // becomes unavailable on this agent.
                            //
                            // --provenance=false disables BuildKit's default
                            // SLSA provenance attestation. Without this flag,
                            // the published image index carries an extra
                            // `unknown/unknown` manifest per platform (the
                            // attestation blob), which GHCR's package UI then
                            // renders as a third "platform" in the docker-pull
                            // dropdown — confusing to anyone copy-pasting the
                            // wrong command. We don't currently consume the
                            // attestation anywhere, so dropping it keeps the
                            // manifest index clean. Flip back to `=true` if
                            // supply-chain requirements emerge.
                            //
                            // Backstop for the Dockerfile's per-fetch retries; re-pushing the same tag is idempotent.
                            // The runtime stage is rebuilt from a fresh pull every time: a reused apt layer shipped v1.0.24
                            // with a Zulu older than the Java4Shell fix (JF-533). The bundle stage stays cached.
                            retry(2) {
                                sh """
                                    docker buildx build \\
                                        --builder jclaw-candidate-builder \\
                                        --pull \\
                                        --no-cache-filter runtime \\
                                        --provenance=false \\
                                        --platform linux/amd64,linux/arm64 \\
                                        -t ${env.CANDIDATE_IMAGE}:${env.BUILD_COMMIT.substring(0, 12)} \\
                                        --metadata-file dist/image-metadata.json \\
                                        --push .
                                """
                            }
                        }
                        // The digest comes from buildx's record of this push, never from a tag, which anyone who can push
                        // can move.
                        sh '''
                            digest=$(jq -er '."containerimage.digest"' dist/image-metadata.json)
                            printf '%s@%s\\n' "$CANDIDATE_IMAGE" "$digest" > dist/CANDIDATE_IMAGE
                        '''
                        // The amd64 image, the one this host runs natively, must boot and report the candidate's version.
                        sh '''
                            image=$(cat dist/CANDIDATE_IMAGE)
                            name="jclaw-smoke-$BUILD_NUMBER"
                            docker rm -f "$name" > /dev/null 2>&1 || true
                            docker run -d --name "$name" --platform linux/amd64 -p 127.0.0.1::9000 "$image" > /dev/null
                            trap 'docker rm -f "$name" > /dev/null 2>&1 || true' EXIT
                            port=$(docker port "$name" 9000/tcp | head -n 1 | sed 's/.*://')
                            status=""
                            for i in $(seq 1 90); do
                                status=$(curl -fsS "http://127.0.0.1:$port/api/status" 2>/dev/null) && break
                                status=""
                                [ "$(docker inspect -f '{{.State.Running}}' "$name")" = true ] || break
                                sleep 2
                            done
                            if ! printf '%s' "$status" | jq -e --arg v "$APP_VERSION" '.status == "ok" and .applicationVersion == $v' > /dev/null 2>&1; then
                                echo "The candidate image did not report ok for $APP_VERSION within 180 s; /api/status answered: ${status:-nothing}. Its log:" >&2
                                docker logs "$name" 2>&1 | tail -n 60 >&2
                                exit 1
                            fi
                            echo "The candidate image boots and reports $APP_VERSION: $image"
                        '''
                        // The image's sidecars need the uv it ships (JF-1514): the worker, provisioned inside the image as
                        // its speech sidecar provisions it, must transcribe the clip the agent's checkout does (JF-1510).
                        // The volume keeps uv's cache, its Pythons and the model between builds.
                        sh '''
                            image=$(cat dist/CANDIDATE_IMAGE)
                            node bin/transcription-smoke.mjs bin/fixtures/speech-smoke.wav --audio-as /tmp/clip.wav -- \\
                                docker run --rm -i --platform linux/amd64 -v "$PWD/bin/fixtures/speech-smoke.wav:/tmp/clip.wav:ro" \\
                                -v jclaw-candidate-smoke-data:/app/data -e HF_HOME=/app/data/hf --entrypoint sh "$image" \\
                                -c 'cd /app/sidecar/asr && exec uv run -q --script transcribe.py --worker'
                        '''
                        // Each release's Java, read off its build log. The arm64 half runs under the QEMU the build set up.
                        // Each platform runs by its own manifest's digest: the image's index digest names both, and once pulled
                        // for one platform it cannot be pulled for the other ("cannot overwrite digest", v1.0.26-rc.3).
                        sh '''
                            image=$(cat dist/CANDIDATE_IMAGE)
                            index=$(docker buildx imagetools inspect --raw "$image")
                            pick='[.manifests[] | select(.platform.os == $os and .platform.architecture == $arch) | .digest] | if length == 1 then .[0] else empty end'
                            for platform in linux/amd64 linux/arm64; do
                                digest=$(printf '%s' "$index" | jq -r --arg os "${platform%/*}" --arg arch "${platform#*/}" "$pick")
                                [ -n "$digest" ] || { echo "The candidate image has no single $platform manifest: $image"; exit 1; }
                                docker pull -q --platform "$platform" "${image%@*}@$digest" > /dev/null
                                echo "Java in the candidate image, $platform:"
                                docker run --rm --platform "$platform" --entrypoint sh "${image%@*}@$digest" -c 'exec "$JAVA_HOME/bin/java" -version' 2>&1
                            done
                        '''
                        archiveArtifacts artifacts: 'dist/CANDIDATE_IMAGE', fingerprint: true
                    }
                }
            }
        }

        stage('Release') {
            when {
                expression { params.RELEASE }
            }
            steps {
                script {
                    def version = "v${env.APP_VERSION}"
                    // The operator's rule: no GitHub Release while Sonar shows any open issue (JF-441).
                    def open = sonarOpenIssues()
                    if (open > 0) {
                        error("Sonar shows ${open} open issue(s), listed above: ${version} is not released while any is open.")
                    }

                    // A release publishes what its candidate build tested, never a rebuild: that build's zips,
                    // checked against the sums it archived, and its image, by digest (JF-449). The builds share
                    // this host, so the files are read from the candidate's archive, and all of it is checked
                    // before anything is published.
                    def found = sh(returnStdout: true,
                                   script: "node bin/candidate-builds.mjs green ${env.BUILD_COMMIT} || true").trim()
                    if (!found) {
                        error("No green candidate build tested ${env.BUILD_COMMIT}, so there are no tested files to publish: " +
                              "${version} can be released only from a /release-check candidate (JF-449).")
                    }
                    def (candidateJob, candidateBuild) = found.tokenize(' ')
                    env.CANDIDATE_JOB = candidateJob
                    env.CANDIDATE_BUILD = candidateBuild
                    sh '''
                        src="$JENKINS_HOME/jobs/$CANDIDATE_JOB/builds/$CANDIDATE_BUILD/archive/dist"
                        for f in jclaw.zip jclaw-bundle.zip jclaw-sbom.cdx.json jclaw-sbom.html PACKAGE_SUMS CANDIDATE_IMAGE; do
                            if [ ! -f "$src/$f" ]; then
                                echo "Candidate build $CANDIDATE_JOB #$CANDIDATE_BUILD has no $f, so there is no tested $f to publish." >&2
                                exit 1
                            fi
                        done
                        rm -rf dist && mkdir dist
                        cp "$src/jclaw.zip" "$src/jclaw-bundle.zip" "$src"/jclaw-?bom.* "$src/PACKAGE_SUMS" "$src/CANDIDATE_IMAGE" dist/
                        if ! ( cd dist && shasum -a 256 -c PACKAGE_SUMS ); then
                            echo "The file marked FAILED above is not the one candidate build $CANDIDATE_JOB #$CANDIDATE_BUILD tested." >&2
                            exit 1
                        fi
                    '''
                    candidateRegistry()
                    sh '''
                        image=$(cat dist/CANDIDATE_IMAGE)
                        if ! docker buildx imagetools inspect --builder jclaw-candidate-builder "$image" > /dev/null; then
                            echo "Candidate build $CANDIDATE_JOB #$CANDIDATE_BUILD's image $image is gone from the candidate registry." >&2
                            exit 1
                        fi
                    '''
                    echo "Creating release: ${version} from candidate build ${env.CANDIDATE_JOB} #${env.CANDIDATE_BUILD}"

                    // No local `git tag` here: /deploy pushes the signed tag once
                    // the release commit's build has passed, and --verify-tag
                    // below refuses a version without one rather than letting
                    // gh mint an unsigned tag at the default branch's head.

                    // GitHub Release with both the source dist and the runnable
                    // bundle attached (delete existing release if re-running).
                    // Both assets live on the same release, so the 'Cleanup Old
                    // Releases' stage (keep last 5) prunes them together — the
                    // bundle gets the same release retention as the dist.
                    //
                    // Release notes come from the release commit body: /release-check
                    // writes a human-authored summary into every
                    // "Release vX.Y.Z" commit, so we surface that on the
                    // release page, without its Co-Authored-By and Claude-Session
                    // trailers. --generate-notes is only the fallback —
                    // it builds notes from merged PRs, and this repo pushes
                    // straight to main with no PRs, so on its own it produces
                    // little more than a "Full Changelog" compare link. The
                    // subject-line guard keeps us from pasting an unrelated
                    // commit's body if a RELEASE build is ever run on a
                    // non-release HEAD.

                    // SHA256SUMS and its two signatures ride on the release so
                    // `jclaw.sh upgrade` and install.sh can prove what they
                    // downloaded before installing it. Bare filenames (no dist/
                    // prefix) because the verifiers match on the asset name as
                    // published. Signed before the old release is deleted, so a
                    // signing failure leaves the published one in place, and in
                    // its own block so the keys reach no other step.
                    // The one-line installers and the release keys are served from the
                    // release, never from GitHub's main: a pull request merged there
                    // changes main before any test or release, and install.sh and
                    // install-docker.sh carry the keys that verify a release.
                    // These copies are the tagged commit's, and SHA256SUMS lists them.
                    // docker-pull-verified.sh is install-docker.sh under its name before
                    // JF-413, so a command written before the rename still works.
                    sh 'cp install.sh install.ps1 install-docker.sh release-signing.pub release-signing-p384.pub dist/ && cp install-docker.sh dist/docker-pull-verified.sh'
                    sh '( cd dist && shasum -a 256 jclaw.zip jclaw-bundle.zip jclaw-?bom.* install.sh install.ps1 install-docker.sh docker-pull-verified.sh release-signing.pub release-signing-p384.pub > SHA256SUMS )'
                    withCredentials([file(credentialsId: 'jclaw-release-signing-key', variable: 'SIGNING_KEY'),
                                     file(credentialsId: 'jclaw-release-signing-key-p384', variable: 'SIGNING_KEY_P384')]) {
                        sh 'bin/sign-release.sh dist/SHA256SUMS'
                    }

                    withCredentials([string(credentialsId: 'github-token', variable: 'GH_TOKEN')]) {
                        sh """
                            gh release delete ${version} --repo tsukhani/jclaw --yes || true

                            : > release-notes.md
                            if [ "\$(git log -1 --format=%s HEAD)" = "Release ${version}" ]; then
                                git log -1 --format=%b HEAD | sed -e '/^Co-Authored-By:/d' -e '/^Claude-Session:/d' > release-notes.md
                            fi
                            if grep -q '[^[:space:]]' release-notes.md; then
                                NOTES_ARG='--notes-file release-notes.md'
                            else
                                NOTES_ARG='--generate-notes'
                            fi

                            gh release create ${version} dist/jclaw.zip dist/jclaw-bundle.zip dist/SHA256SUMS dist/SHA256SUMS.sig dist/SHA256SUMS.p384.sig \
                                dist/jclaw-?bom.* dist/install.sh dist/install.ps1 dist/install-docker.sh dist/docker-pull-verified.sh \
                                dist/release-signing.pub dist/release-signing-p384.pub \
                                --repo tsukhani/jclaw --verify-tag \
                                --title "JClaw ${version}" \
                                \$NOTES_ARG
                        """

                        // The candidate's image, copied by digest: a copy of one index under new tags keeps its
                        // digest, and the check below holds the published tag to it.
                        sh '''
                            echo "$GH_TOKEN" | docker login ghcr.io -u tsukhani --password-stdin
                            docker buildx imagetools create --builder jclaw-candidate-builder \
                                -t "ghcr.io/tsukhani/jclaw:v$APP_VERSION" \
                                -t ghcr.io/tsukhani/jclaw:latest \
                                "$(cat dist/CANDIDATE_IMAGE)"
                        '''

                        // Whoever holds the push credential can repoint a tag; nobody can change what a
                        // digest names. So the digest goes on the release, signed, for a pull by digest.
                        // It is the candidate's, from buildx's record of the push it tested, not asked of
                        // the registry by tag, which would sign whatever the tag pointed at by then.
                        sh '''
                            digest=$(sed 's/.*@//' dist/CANDIDATE_IMAGE)
                            published=$(docker buildx imagetools inspect "ghcr.io/tsukhani/jclaw:v$APP_VERSION" \
                                --format '{{json .Manifest}}' | jq -er .digest)
                            if [ "$published" != "$digest" ]; then
                                echo "ghcr.io/tsukhani/jclaw:v$APP_VERSION names $published, not the tested $digest." >&2
                                exit 1
                            fi
                            printf 'v%s  ghcr.io/tsukhani/jclaw@%s\\n' "$APP_VERSION" "$digest" > dist/IMAGE_DIGEST
                        '''
                        withCredentials([file(credentialsId: 'jclaw-release-signing-key', variable: 'SIGNING_KEY'),
                                         file(credentialsId: 'jclaw-release-signing-key-p384', variable: 'SIGNING_KEY_P384')]) {
                            sh 'bin/sign-release.sh dist/IMAGE_DIGEST'
                        }
                        sh "gh release upload ${version} dist/IMAGE_DIGEST dist/IMAGE_DIGEST.sig dist/IMAGE_DIGEST.p384.sig --repo tsukhani/jclaw --clobber"
                    }
                }
            }
        }

        stage('Publish Dev Container') {
            when {
                expression { params.PUBLISH_DEVCONTAINER && !params.CANDIDATE }
            }
            steps {
                // script{} wrapper is required, not cosmetic: Declarative
                // validates every entry in a steps block (including inside a
                // block-scoped step like withCredentials) against the known
                // step list, and dockerPrelude() is a script-level method, not
                // a step. The Release stage already sits inside a script{}.
                script {
                    withCredentials([string(credentialsId: 'github-token', variable: 'GH_TOKEN')]) {
                        // Same multi-arch buildx pattern as Candidate Image:
                        // amd64 covers Intel/AMD Linux + Windows hosts; arm64
                        // covers Apple Silicon + Linux ARM. Shares the
                        // jclaw-builder buildx instance and the QEMU binfmt
                        // refresh via dockerPrelude() so cross-arch RUN steps
                        // have working emulation. --provenance=false keeps the
                        // GHCR package index clean (no stray unknown/unknown
                        // manifests).
                        //
                        // Single :latest tag only — the Dev Container Dockerfile
                        // changes infrequently (Java/Node/Play/base bumps every
                        // few months at most for a project this size), and any
                        // historical state is recoverable from git via
                        // `git checkout <sha> && docker buildx build -f .devcontainer/Dockerfile .`.
                        // The context is the repo root, as devcontainer.json's
                        // is: the Dockerfile COPYs .play-version from there.
                        // GHCR's untagged-orphan accumulation rate at this
                        // publish cadence is negligible; if it ever becomes a
                        // storage concern, add a cleanup stage modeled on
                        // `Cleanup Old Releases` below.
                        // --no-cache: every publish reruns apt, so it ships the newest zulu25-jdk and OS packages
                        // rather than a layer an earlier publish cached (JF-533).
                        dockerPrelude()
                        retry(2) {
                            sh '''
                                docker buildx build \\
                                    --no-cache \\
                                    --provenance=false \\
                                    --platform linux/amd64,linux/arm64 \\
                                    -t ghcr.io/tsukhani/jclaw-devcontainer:latest \\
                                    --push \\
                                    -f .devcontainer/Dockerfile \\
                                    .
                            '''
                        }
                    }
                }
            }
        }

        stage('Cleanup Old Releases') {
            when {
                expression { params.RELEASE }
            }
            steps {
                catchError(buildResult: 'SUCCESS', stageResult: 'UNSTABLE') {
                    withCredentials([string(credentialsId: 'github-token', variable: 'GH_TOKEN')]) {
                        // Keep only the 5 most recent GitHub Releases.
                        sh '''
                            echo "Pruning old GitHub Releases (keeping last 5)..."
                            gh release list --repo tsukhani/jclaw --limit 100 \
                                --json tagName,createdAt \
                                | jq -r 'sort_by(.createdAt) | reverse | .[5:] | .[].tagName' \
                                | while read tag; do
                                    [ -z "$tag" ] && continue
                                    echo "Deleting release: $tag"
                                    gh release delete "$tag" --repo tsukhani/jclaw --yes || true
                                done
                        '''

                        // Images follow the Releases kept above. Never count package versions here:
                        // one multi-arch image is three of them, so a count deletes images a kept
                        // Release still lists in its signed IMAGE_DIGEST.
                        sh '''
                            echo "Pruning GHCR images no kept Release needs..."
                            node bin/ghcr-prune.mjs --apply
                        '''

                        // The release is the zips' home now, so the candidate's staging copies go, each once the
                        // release lists it. The build keeps its log, test results, lists, PACKAGE_SUMS and CANDIDATE_IMAGE
                        // as the record of what tested the release, until the job's retention takes it. A RELEASE
                        // build of this version run again refuses at the Release stage's check, before touching
                        // the published release (JF-465).
                        sh '''
                            dist="$JENKINS_HOME/jobs/$CANDIDATE_JOB/builds/$CANDIDATE_BUILD/archive/dist"
                            for f in jclaw.zip jclaw-bundle.zip; do
                                if gh release view "v$APP_VERSION" --repo tsukhani/jclaw --json assets --jq '.assets[].name' | grep -qxF "$f"; then
                                    rm -f "$dist/$f"
                                    echo "Deleted $f from candidate build $CANDIDATE_JOB #$CANDIDATE_BUILD: v$APP_VERSION holds it now."
                                else
                                    echo "v$APP_VERSION lists no $f, so candidate build $CANDIDATE_JOB #$CANDIDATE_BUILD keeps its copy." >&2
                                fi
                            done
                        '''

                        // A candidate's image lives as long as its kept build: /deploy un-keeps the builds no
                        // release will publish, and the registry frees their layers once nothing tags them. The
                        // kept builds are in the candidate job, so their records are read on this host. The one this
                        // build published is in GHCR now, though /deploy un-keeps it only after this build (JF-465).
                        script {
                            env.KEPT_CANDIDATES = sh(returnStdout: true,
                                script: "node bin/candidate-builds.mjs kept --except ${env.BUILD_COMMIT}").trim()
                        }
                        // garbage-collect deletes layers from disk but not from the running registry's in-memory
                        // blob cache, which then answers 200 with no data for them: the next candidate's push skips
                        // them and its smoke boot fails on `unexpected EOF` (JF-508). The restart drops that cache.
                        sh '''
                            echo "Pruning candidate images no kept candidate build needs..."
                            node bin/candidate-registry.mjs prune --keep "$KEPT_CANDIDATES"
                            docker exec jclaw-candidate-registry registry garbage-collect --delete-untagged \
                                /etc/distribution/config.yml > /dev/null
                            docker restart jclaw-candidate-registry > /dev/null
                            for i in $(seq 1 30); do curl -fsS -o /dev/null http://127.0.0.1:5000/v2/ && break; sleep 1; done
                        '''

                        // Prune BuildKit cache older than 30 days. The image
                        // builds use `docker buildx` with the docker-container
                        // driver, which stores per-platform layer cache inside
                        // each builder container's volume. That cache is
                        // invisible to `docker system prune` unless we scope to
                        // the named builder. Without this, the Threadripper
                        // agent's BuildKit cache grows unbounded (up to
                        // BuildKit's 10%-of-disk default) until LRU eviction
                        // kicks in. 720h = 30 days keeps recent entries warm
                        // for incremental builds while reaping fossils; adjust
                        // `until=` down if disk pressure surfaces. The `|| true`
                        // swallows transient prune failures so they don't mark
                        // an otherwise-green release UNSTABLE.
                        sh '''
                            echo "Pruning BuildKit cache older than 30 days..."
                            for builder in jclaw-builder jclaw-candidate-builder; do
                                docker buildx prune --builder "$builder" \
                                    --filter 'until=720h' \
                                    --force || true
                            done
                        '''
                    }
                }
            }
        }
    }

    post {
        success {
            // The record Setup reads. A build that skipped Test writes it too:
            // its commit passed the whole suite in the build it read it from.
            script {
                currentBuild.description = "tested ${env.BUILD_COMMIT}"
                // Its zips and image are what its release publishes, so the build outlives the job's retention
                // until /deploy un-keeps it (bin/candidate-keep.mjs).
                if (params.CANDIDATE) {
                    currentBuild.keepLog = true
                }
            }
        }
        cleanup {
            // Wipe the workspace EXCEPT .gradle/ and .git/. gradle.properties
            // sets org.gradle.configuration-cache=true, and Gradle stores those
            // entries in <project>/.gradle/configuration-cache — so a blanket
            // cleanWs() guaranteed a cold configuration on every Gradle
            // invocation (this pipeline runs two or three per build, against a
            // Kotlin-DSL script that validates the play1 fork and declares a
            // large dependency graph). Excluding it lets the cache actually hit.
            //
            // .git is excluded for a different reason: emptied, it was left
            // standing and every build opened with "Workspace has a .git
            // repository, but it appears to be corrupt" followed by a full
            // re-clone. Keeping the repo makes that an incremental fetch
            // instead; the working tree is still wiped here and force-checked-out
            // to the build's own sha.
            //
            // deleteDirs: without it cleanWs deletes files only, and every folder
            // a build made stayed for the next: a test renaming an agent onto a
            // name an earlier build had used found its empty workspace folder
            // and was refused (JF-920; 25,769 such folders had piled up).
            //
            // An empty include set means "everything", so the EXCLUDE entries
            // below are the whole filter; each pair keeps a directory itself
            // and its contents.
            cleanWs(deleteDirs: true, patterns: [
                [pattern: '.gradle/**', type: 'EXCLUDE'],
                [pattern: '.gradle', type: 'EXCLUDE'],
                [pattern: '.git/**', type: 'EXCLUDE'],
                [pattern: '.git', type: 'EXCLUDE'],
            ])
        }
    }
}
