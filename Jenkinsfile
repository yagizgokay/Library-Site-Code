// Library Site: Jenkins declarative pipeline (LIB-3)
//
// Flow: Checkout -> Build & Test -> Package -> Docker Image -> Deploy (test env) -> Smoke test
//       (deploy or smoke failure => automatic rollback to library-site:last-good).
//
// Job type: works as a Multibranch Pipeline job (BRANCH_NAME is set) AND as a plain
// "Pipeline script from SCM" job (only GIT_BRANCH = origin/main is set). Deploy gating uses
// env.IS_MAIN, computed in Checkout from both variables (review PR-LIB-3 comment 1).
// The image is built from the jar tested in "Build & Test" (review PR-LIB-3 comment 2).
//
// Quality gate: in a declarative pipeline a failing stage marks the build FAILED and Jenkins
// SKIPS ALL LATER STAGES by default. So if any test fails in "Build & Test", nothing is packaged,
// no image is built and nothing is deployed. We rely on this default on purpose; do not add
// catchError/unstable wrappers around the test stage.
//
// Agent requirements: JDK 21, Docker Engine + Compose v2, curl; the agent must reach
// localhost:8081 (the test environment runs on the same host). Jenkins credential
// 'library-test-db' (username/password) holds the test database account.

pipeline {
    agent any

    options {
        timestamps()
        buildDiscarder(logRotator(numToKeepStr: '20', artifactNumToKeepStr: '10'))
        disableConcurrentBuilds()
        timeout(time: 30, unit: 'MINUTES')
    }

    triggers {
        // Poll Git every ~5 minutes. With the GitHub plugin and a repository webhook,
        // replace this with: githubPush()
        pollSCM('H/5 * * * *')
    }

    environment {
        APP_NAME     = 'library-site'
        COMPOSE_PROJ = 'library-test'
        HEALTH_URL   = 'http://localhost:8081/actuator/health'
        LAST_GOOD    = 'deploy/last-good-tag'   // second record; primary is the image tag library-site:last-good
    }

    stages {
        stage('Checkout') {
            steps {
                script {
                    def scmVars = checkout scm
                    env.GIT_BRANCH = scmVars?.GIT_BRANCH ?: env.GIT_BRANCH
                    // Multibranch jobs set BRANCH_NAME=main; plain Pipeline jobs only GIT_BRANCH=origin/main.
                    env.IS_MAIN = ((env.BRANCH_NAME == 'main') ||
                                   ((env.GIT_BRANCH ?: '') ==~ /(origin\/)?main/)).toString()
                    env.GIT_COMMIT = sh(script: 'git rev-parse HEAD', returnStdout: true).trim()
                    env.SHORT_SHA  = env.GIT_COMMIT.take(7)
                    env.VERSION    = sh(script: './mvnw -q -B help:evaluate -Dexpression=project.version -DforceStdout',
                                        returnStdout: true).trim()
                    env.IMAGE_TAG  = "${env.VERSION}-${env.SHORT_SHA}"
                    currentBuild.displayName = "#${env.BUILD_NUMBER} ${env.IMAGE_TAG}"
                }
                echo "Commit ${env.GIT_COMMIT} (short ${env.SHORT_SHA}), version ${env.VERSION}, branch ${env.BRANCH_NAME ?: env.GIT_BRANCH ?: 'n/a'}, deploy=${env.IS_MAIN}"
            }
        }

        stage('Build & Test') {
            steps {
                // Unit + integration (failsafe) + acceptance tests and the JaCoCo report.
                sh './mvnw -B clean verify'
            }
            post {
                always {
                    junit testResults: 'target/surefire-reports/*.xml, target/failsafe-reports/*.xml',
                          allowEmptyResults: true
                    // With the Jenkins JaCoCo/Coverage plugin installed this can be replaced by:
                    //   recordCoverage(tools: [[parser: 'JACOCO', pattern: 'target/site/jacoco/jacoco.xml']])
                    archiveArtifacts artifacts: 'target/site/jacoco/**', allowEmptyArchive: true
                }
            }
        }

        stage('Package') {
            steps {
                archiveArtifacts artifacts: 'target/library-site.jar', fingerprint: true
            }
        }

        stage('Docker Image') {
            // Runs on every branch so a broken Dockerfile fails before merge (comment 7);
            // only main is deployed. The image COPYs target/library-site.jar from Build & Test.
            steps {
                sh '''
                    docker build \
                      --build-arg GIT_COMMIT=${GIT_COMMIT} \
                      --build-arg VERSION=${VERSION} \
                      -t ${APP_NAME}:${IMAGE_TAG} .
                    docker image inspect ${APP_NAME}:${IMAGE_TAG} \
                      --format '{{ index .Config.Labels "org.opencontainers.image.revision" }}' \
                      | grep -qx "${GIT_COMMIT}"
                '''
            }
        }

        stage('Deploy to test env') {
            when { expression { env.IS_MAIN == 'true' } }
            steps {
                script { env.DEPLOY_ATTEMPTED = 'true' }   // pipeline-level post rolls back from here on
                withCredentials([usernamePassword(credentialsId: 'library-test-db',
                                                  usernameVariable: 'DB_USER',
                                                  passwordVariable: 'DB_PASSWORD')]) {
                    // Compose reads DB_USER/DB_PASSWORD/IMAGE_TAG from the environment (.env is
                    // not used on the CI agent, so no secret is written to disk).
                    sh 'IMAGE_TAG=${IMAGE_TAG} docker compose -p ${COMPOSE_PROJ} up -d --wait db'
                    sh 'IMAGE_TAG=${IMAGE_TAG} docker compose -p ${COMPOSE_PROJ} up -d --no-deps app'
                }
            }
        }

        stage('Smoke test') {
            when { expression { env.IS_MAIN == 'true' } }
            steps {
                sh '''
                    set +e
                    deadline=$(( $(date +%s) + 60 ))
                    while [ "$(date +%s)" -lt "$deadline" ]; do
                        body=$(curl -fsS "$HEALTH_URL" 2>/dev/null)
                        if echo "$body" | grep -q '"status":"UP"'; then
                            echo "Health check UP: $body"
                            exit 0
                        fi
                        sleep 3
                    done
                    echo "Health check did not report UP within 60 s (last response: ${body:-none})"
                    exit 1
                '''
            }
            post {
                success {
                    // The Docker-host tag survives a workspace wipe (comment 3); the file is a second record.
                    sh '''
                        docker tag ${APP_NAME}:${IMAGE_TAG} ${APP_NAME}:last-good
                        mkdir -p deploy && echo "${IMAGE_TAG}" > ${LAST_GOOD}
                    '''
                    archiveArtifacts artifacts: "${LAST_GOOD}", fingerprint: false
                    echo "Recorded ${env.IMAGE_TAG} as last good image (${env.APP_NAME}:last-good)"
                }
            }
        }
    }

    post {
        failure {
            echo "Build ${env.BUILD_NUMBER} FAILED for ${env.IMAGE_TAG ?: env.GIT_COMMIT}. See stage logs; later stages were skipped."
            script {
                // Rollback whenever the app container may have been touched: a failure in Deploy
                // itself (e.g. `up --no-deps app` errors part-way) or in Smoke test (comment 4).
                if (env.DEPLOY_ATTEMPTED == 'true') {
                    echo 'Deploy or smoke test failed - rolling back to the last good image'
                    withCredentials([usernamePassword(credentialsId: 'library-test-db',
                                                      usernameVariable: 'DB_USER',
                                                      passwordVariable: 'DB_PASSWORD')]) {
                        sh '''
                            docker compose -p ${COMPOSE_PROJ} logs --tail=200 app || true
                            if docker image inspect ${APP_NAME}:last-good >/dev/null 2>&1; then
                                PREV=last-good
                            elif [ -s "$LAST_GOOD" ]; then
                                PREV=$(cat "$LAST_GOOD")
                            else
                                echo "No last-good image or $LAST_GOOD file - nothing to roll back to. Stopping the broken app."
                                docker compose -p ${COMPOSE_PROJ} stop app || true
                                exit 0
                            fi
                            echo "Re-deploying ${APP_NAME}:$PREV"
                            IMAGE_TAG=$PREV docker compose -p ${COMPOSE_PROJ} up -d --no-deps app
                            for i in $(seq 1 20); do
                                curl -fsS "$HEALTH_URL" | grep -q '"status":"UP"' && { echo "Rollback to $PREV is UP"; exit 0; }
                                sleep 3
                            done
                            echo "Rollback to $PREV did not become healthy - manual action needed (docs/operations.md)"
                        '''
                    }
                }
            }
        }
    }
}
