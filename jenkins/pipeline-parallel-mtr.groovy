library changelog: false, identifier: 'lib@master', retriever: modernSCM([
    $class: 'GitSCMSource',
    remote: 'https://github.com/Percona-Lab/jenkins-pipelines.git',
    credentialsId: 'JNKPercona-git'
])

// Cache configuration constants
// These values are hardcoded based on team requirements:
// - CCACHE_MAXSIZE: 8GB is sufficient for all build types including sanitizers
// - Retention: 60 days for normal builds, 120 days for ASAN/Valgrind builds
//
// These constants override the default retention values in the ccacheUpload shared library:
// - CACHE_RETENTION_DAYS_NORMAL: Used for standard builds
// - CACHE_RETENTION_DAYS_SANITIZER: Used for ASAN/Valgrind builds (tested once per 90-day release cycle)
//
// S3 Lifecycle Configuration Requirements:
// The S3 bucket must have lifecycle rules configured with tag-based expiration:
// - Tag "RetentionDays" = "60" → Expire after 60 days
// - Tag "RetentionDays" = "120" → Expire after 120 days
// These tags are automatically set by ccacheUpload() based on the cacheRetentionDays parameter.
// For configuration details, see PKG-769.
//
// Note for Hetzner Object Storage:
// Hetzner S3-compatible storage supports lifecycle policies but with limitations:
// - Tag-based rules are NOT supported - only prefix-based or bucket-wide rules
// - Lifecycle policies require versioning to be either disabled or enabled (not suspended)
// - Current implementation uses tag-based retention which won't work on Hetzner
// - TODO: Implement prefix-based paths for Hetzner with expiry dates (e.g., /ccache/60d/, /ccache/120d/)
//         to enable automatic object expiration via Hetzner lifecycle policies
final String CCACHE_MAXSIZE = '8G'
final int CACHE_RETENTION_DAYS_NORMAL = 60
final int CACHE_RETENTION_DAYS_SANITIZER = 120

PIPELINE_TIMEOUT = 24
MAX_S3_RETRIES = 12
S3_ROOT_DIR = 's3://ps-build-cache'
// boolean default is false, 1st item unused.
WORKER_ABORTED = new boolean[9]
BUILD_NUMBER_BINARIES_FOR_RERUN = 0
BUILD_TRIGGER_BY = ''
WORK_DIR = 'work'
SERVER_VERSION = '1.0.0'

LABEL = ''
MICRO_LABEL = ''
CLOUD_CHOSEN = ''

// functions start here
// A failed copy only warns: Jenkins archives the same results, and an error here would skip the JUnit report.
void syncDirToS3(String SRC_DIRECTORY, String DST_DIRECTORY, String EXCLUDE_PATTERN) {
    echo "Sync ${SRC_DIRECTORY} directory to S3 ${S3_ROOT_DIR}/${DST_DIRECTORY}. Exclude: ${EXCLUDE_PATTERN}. Max retries: ${MAX_S3_RETRIES}"
    withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: AWS_CREDENTIALS_ID, secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
        sh """
            retry=0
            S3_PATH=${S3_ROOT_DIR}/${DST_DIRECTORY}/
            until [ \$retry -eq ${MAX_S3_RETRIES} ] || aws s3 sync --no-progress --exclude '${EXCLUDE_PATTERN}' ${SRC_DIRECTORY} \$S3_PATH; do
                sleep 5
                retry=\$((retry+1))
            done
            if [ \$retry -eq ${MAX_S3_RETRIES} ]; then
                echo "WARNING: ${SRC_DIRECTORY} was not copied to \$S3_PATH, all ${MAX_S3_RETRIES} attempts failed"
            fi
        """
    }
}

void uploadFileToS3(String SRC_FILE_PATH, String DST_DIRECTORY, String DST_FILE_NAME) {
    echo "Upload ${SRC_FILE_PATH} file to S3 ${S3_ROOT_DIR}/${DST_DIRECTORY}/${DST_FILE_NAME}. Max retries: ${MAX_S3_RETRIES}"
    withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: AWS_CREDENTIALS_ID, secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
        sh """
            retry=0
            S3_PATH=${S3_ROOT_DIR}/${DST_DIRECTORY}/${DST_FILE_NAME}
            until aws s3 cp --no-progress ${SRC_FILE_PATH} \$S3_PATH; do
                retry=\$((retry+1))
                if [ \$retry -ge ${MAX_S3_RETRIES} ]; then
                    echo "ERROR: upload of ${SRC_FILE_PATH} to \$S3_PATH failed ${MAX_S3_RETRIES} times"
                    exit 1
                fi
                sleep 5
            done
        """
    }
}

// True when the repository answers an anonymous git request. Unknown or unreachable counts as private.
boolean repoIsPublic(String REPO) {
    def repoUrl = (REPO ?: '').trim().replaceAll('/+$', '').replaceAll('\\.git$', '')
    if (!repoUrl.startsWith('https://')) {
        return false
    }
    def httpCode = sh(returnStdout: true, script: """#!/bin/bash
        curl -q -s -o /dev/null -w '%{http_code}' --max-time 20 '${repoUrl}.git/info/refs?service=git-upload-pack' || true
    """).trim()
    return httpCode == '200'
}

// Appends a download line for an uploaded object to the public_url artifact.
// Public repositories get a 7-day presigned link, kept out of the console log.
// Private or unknown repositories get the authenticated aws s3 cp command only.
void appendDownloadLink(String LABEL, String S3_KEY) {
    if (env.REPO_IS_PUBLIC != 'yes') {
        sh "echo '${LABEL} - aws s3 cp ${S3_ROOT_DIR}/${S3_KEY} .' >> public_url"
        return
    }
    withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: AWS_CREDENTIALS_ID, secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
        sh """#!/bin/bash
            URL=\$(aws s3 presign --region us-east-2 --expires-in 604800 ${S3_ROOT_DIR}/${S3_KEY} 2>/dev/null) || URL="aws s3 cp ${S3_ROOT_DIR}/${S3_KEY} ."
            echo "${LABEL} - \${URL}" >> public_url
        """
    }
}

void downloadFileFromS3(String SRC_DIRECTORY, String SRC_FILE_NAME, String DST_PATH) {
    echo "Downloading ${S3_ROOT_DIR}/${SRC_DIRECTORY}/${SRC_FILE_NAME} from S3 to ${DST_PATH} . Max retries: ${MAX_S3_RETRIES}"
    withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: AWS_CREDENTIALS_ID, secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
        sh """
            retry=0
            S3_PATH=${S3_ROOT_DIR}/${SRC_DIRECTORY}/${SRC_FILE_NAME}
            until [ \$retry -eq ${MAX_S3_RETRIES} ] || aws s3 cp --no-progress \$S3_PATH ${DST_PATH}; do
                sleep 5
                retry=\$((retry+1))
            done
        """
    }
}

void downloadFilesForTests() {
    downloadFileFromS3("${BUILD_TAG_BINARIES}", 'binary.tar.gz', "./${WORK_DIR}/binary.tar.gz")
}

void prepareWorkspace(Integer WORKER_ID, boolean UNIT_TESTS) {
    withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: AWS_CREDENTIALS_ID, secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
        sh """#!/bin/bash
            echo "prepareWorkspace for MTR worker ${WORKER_ID}"
            whoami
            ls -l

            sudo git log --oneline -10
            sudo git reset --hard

            wipe_work_dir() {
                # "git clean" doesn't remove "sources/" because of ".gitignore"
                sudo git clean -xdf || :
                sudo rm -rf sources

                # Ensure WORK_DIR is really clean (helps with re-runs / retries).
                # "git clean" may leave parts of work/extract behind (e.g. "Directory not empty")
                sudo rm -rf ${WORK_DIR}
            }

            # "sources" + "work/build" required for running unit tests are valid only for "Test 1" (WORKER #1) but not for retry/re-runs
            if [ "$WORKER_ID" = "1" ] && [ "$UNIT_TESTS" != "false" ]; then
                if [ -d sources ]; then
                    sudo cat sources/MYSQL_VERSION || :
                    if ! sudo git -C sources status >/dev/null 2>&1; then
                        echo "Warning: Git repo in ./sources is broken, removing it. It should happen only for re-runs."
                        sudo GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_SYSTEM=/dev/null git -C sources -c safe.directory="$WORKSPACE/sources" log --oneline -10 || :
                        wipe_work_dir
                    else
                        sudo git -C sources log --oneline -10
                        sudo git -C sources reset --hard
                        sudo git -C sources clean -xdf -e . || :
                        sudo git -C sources submodule update --init || :
                        sudo rm -rf ${WORK_DIR}/extract ${WORK_DIR}/results ${WORK_DIR}/walltimes || :
                        sudo rm -f  ${WORK_DIR}/binary.tar.gz ${WORK_DIR}/mtr-test_*.log || :
                    fi
                else
                    echo "Warning: Missing 'sources' for MTR worker ${WORKER_ID}. It should happen only for re-runs."
                    wipe_work_dir
                fi
            else
                wipe_work_dir
            fi

            # import apt_get_retry(), yum_retry() from utils.inc.sh
            source ./local/utils.inc.sh

            # For LABEL host jq is required by keyring_vault; zstd is required for valgrind runs
            if [ -f /usr/bin/yum ]; then
                yum_retry makecache
                yum_retry -y install jq zstd
            else
                apt_get_retry update
                apt_get_retry install -y jq zstd
            fi
        """
    }
}

void cleanWorkspace(Integer WORKER_ID) {
    echo "[INFO] Worker ${WORKER_ID}: cleaning up workspace."
    sh """
        # "git clean" doesn't remove "sources/" because of ".gitignore"
        sudo git clean -xdf || :
        sudo rm -rf sources

        # Ensure WORK_DIR is really clean (helps with re-runs / retries).
        sudo rm -rf ${WORK_DIR}
    """
}

void doTests(String WORKER_ID, String SUITES, String STANDALONE_TESTS = '', boolean UNIT_TESTS = false, boolean CIFS_TESTS = false, boolean KV_TESTS = false, boolean PS_PROTOCOL_TESTS = false, boolean KMIP_TESTS = false) {
    withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: AWS_CREDENTIALS_ID, secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
        withCredentials([
            string(credentialsId: VAULT_V1_DEV_ROOT_TOKEN, variable: VAULT_V1_DEV_ROOT_TOKEN),
            string(credentialsId: VAULT_V2_DEV_ROOT_TOKEN, variable: VAULT_V2_DEV_ROOT_TOKEN)]) {
            sh """#!/bin/bash
                echo "Starting MTR worker ${WORKER_ID}, SUITES: ${SUITES}, STANDALONE_TESTS: ${STANDALONE_TESTS}, UNIT_TESTS: ${UNIT_TESTS}, CIFS_TESTS: ${CIFS_TESTS}, KV_TESTS: ${KV_TESTS}, PS_PROTOCOL_TESTS: ${PS_PROTOCOL_TESTS}, KMIP_TESTS: ${KMIP_TESTS}"

                if [[ "${CIFS_TESTS}" == "true" ]]; then
                    echo "Preparing filesystem for CIFS tests"

                    if [ -f /usr/bin/yum ]; then
                        sudo yum -y install dosfstools
                    else
                        sudo apt-get install -y dosfstools
                    fi

                    if [[ ! -f /mnt/ci_disk_${CMAKE_BUILD_TYPE}.img ]] && [[ -z \$(mount | grep /mnt/ci_disk_dir_${CMAKE_BUILD_TYPE}) ]]; then
                        sudo dd if=/dev/zero of=/mnt/ci_disk_${CMAKE_BUILD_TYPE}.img bs=1G count=10
                        sudo /sbin/mkfs.vfat /mnt/ci_disk_${CMAKE_BUILD_TYPE}.img
                        sudo mkdir -p /mnt/ci_disk_dir_${CMAKE_BUILD_TYPE}
                        sudo mount -o loop -o uid=1001 -o gid=1001 -o check=r /mnt/ci_disk_${CMAKE_BUILD_TYPE}.img /mnt/ci_disk_dir_${CMAKE_BUILD_TYPE}
                    fi
                fi

                if [[ "${UNIT_TESTS}" == "false" ]]; then
                    echo "Disabling unit tests"
                    MTR_ARGS=\${MTR_ARGS//"--unit-tests-report"/""}
                fi
                if [[ "${CIFS_TESTS}" == "false" ]]; then
                    echo "Disabling CIFS mtr"
                    CI_FS_MTR=no
                else
                    echo "Enabling CIFS mtr"
                    CI_FS_MTR=yes
                fi
                if [[ "${PS_PROTOCOL_TESTS}" == "false" ]]; then
                    echo "Disabling PS_PROTOCOL mtr"
                    WITH_PS_PROTOCOL=no
                else
                    echo "Enabling PS_PROTOCOL mtr"
                    WITH_PS_PROTOCOL=yes
                fi
                if [[ "${KV_TESTS}" == "false" ]]; then
                    echo "Disabling Keyring Vault mtr"
                    KEYRING_VAULT_MTR=no
                else
                    echo "Enabling Keyring Vault mtr"
                    KEYRING_VAULT_MTR=yes
                fi
                if [[ "${KMIP_TESTS}" == "false" ]]; then
                    echo "Disabling Keyring KMIP mtr"
                    KEYRING_KMIP_MTR=no
                else
                    echo "Enabling Keyring KMIP mtr"
                    KEYRING_KMIP_MTR=yes
                fi

                MTR_STANDALONE_TESTS="${STANDALONE_TESTS}"
                export MTR_SUITES="${SUITES}"
                export SERVER_VERSION="${SERVER_VERSION}"

                aws ecr-public get-login-password --region us-east-1 | docker login -u AWS --password-stdin public.ecr.aws/e7j3v3n0
                sg docker -c "
                    if [ \$(docker ps -a -q | wc -l) -ne 0 ]; then
                        docker ps -q | xargs docker stop --time 1 || :
                        docker rm --force consul vault-prod-v{1..2} vault-dev-v{1..2} kms || :
                    fi
                    ./docker/run-test-parallel-mtr ${DOCKER_OS} ${WORKER_ID} ${WORKSPACE}/${WORK_DIR}
                "
            """
        }  // withCredentials
    }  // withCredentials
}

void doTestWorkerJobWithoutGuard(Integer WORKER_ID, String SUITES, String STANDALONE_TESTS = '', boolean UNIT_TESTS = false, boolean CIFS_TESTS = false, boolean KV_TESTS = false, boolean PS_PROTOCOL_TESTS = false, boolean KMIP_TESTS = false) {
    timeout(time: PIPELINE_TIMEOUT, unit: 'HOURS') {
        try {
            script {
                echo "NODE_NAME = ${env.NODE_NAME}"
                echo "JENKINS_SCRIPTS_BRANCH: ${JENKINS_SCRIPTS_BRANCH}"
                echo "JENKINS_SCRIPTS_REPO: ${JENKINS_SCRIPTS_REPO}"
                sh 'which git'
                sh '''
                    uname -a
                    echo "===== nproc=$(nproc --all)"
                    cat /proc/cpuinfo | grep "model name" | uniq
                    lscpu || :
                    free -m; echo
                    df -Th
                    ulimit -a
                '''
            }

            git branch: JENKINS_SCRIPTS_BRANCH, credentialsId: 'JNKPercona-git', url: JENKINS_SCRIPTS_REPO

            script {
                prepareWorkspace(WORKER_ID, UNIT_TESTS)
                downloadFilesForTests()
                doTests(WORKER_ID.toString(), SUITES, STANDALONE_TESTS, UNIT_TESTS, CIFS_TESTS, KV_TESTS, PS_PROTOCOL_TESTS, KMIP_TESTS)
            }
            echo "[INFO] Worker ${WORKER_ID} finished MTR testing."
        } catch (err) {
            echo "[WARNING] Worker ${WORKER_ID} failed with error: ${err}"
            throw err // rethrow so outer catchError or pipeline failure handling still works
        } finally {
            try {
                archiveArtifacts "${WORK_DIR}/*.log*,${WORK_DIR}/walltimes/*.txt,${WORK_DIR}/results/ps80-test-mtr_logs-*.tar.gz"

                // This is questionable. Do we need result XMLs in S3 cache while Jenkins archives them as well?
                syncDirToS3("./${WORK_DIR}/results/", "${BUILD_TAG_BINARIES}", 'mtr_var/*')
                step([$class: 'JUnitResultArchiver', testResults: "${WORK_DIR}/results/*.xml", healthScaleFactor: 1.0, keepLongStdio: false])
            } finally {
                // Cleanup must also run when artifact or report publishing fails.
                cleanWorkspace(WORKER_ID)
            }

            echo "[INFO] Worker ${WORKER_ID} completed."
        }
    }
}

void doTestWorkerJobWithGuard(Integer WORKER_ID, String SUITES, String STANDALONE_TESTS = '', boolean UNIT_TESTS = false, boolean CIFS_TESTS = false, boolean KV_TESTS = false, boolean PS_PROTOCOL_TESTS = false, boolean KMIP_TESTS = false) {
    catchError(buildResult: 'UNSTABLE') {
        script {
            WORKER_ABORTED[WORKER_ID] = true
            echo "WORKER_${WORKER_ID.toString()}_ABORTED = true"
        }
        doTestWorkerJobWithoutGuard(WORKER_ID, SUITES, STANDALONE_TESTS, UNIT_TESTS, CIFS_TESTS, KV_TESTS, PS_PROTOCOL_TESTS, KMIP_TESTS)
        script {
            WORKER_ABORTED[WORKER_ID] = false
            echo "WORKER_${WORKER_ID.toString()}_ABORTED = false"
        }
    } // catch
}

void doTestWorkerJob(Integer WORKER_ID, String SUITES, String STANDALONE_TESTS = '', boolean UNIT_TESTS = false, boolean CIFS_TESTS = false, boolean KV_TESTS = false, boolean PS_PROTOCOL_TESTS = false, boolean KMIP_TESTS = false) {
    script {
        if (env.ALLOW_ABORTED_WORKERS_RERUN == 'true') {
            doTestWorkerJobWithGuard(WORKER_ID, SUITES, STANDALONE_TESTS, UNIT_TESTS, CIFS_TESTS, KV_TESTS, PS_PROTOCOL_TESTS, KMIP_TESTS)
        } else {
            doTestWorkerJobWithoutGuard(WORKER_ID, SUITES, STANDALONE_TESTS, UNIT_TESTS, CIFS_TESTS, KV_TESTS, PS_PROTOCOL_TESTS, KMIP_TESTS)
        }
    }
}

void checkoutSources() {
    echo 'Checkout PS sources'
    withCredentials([string(credentialsId: 'JNKPercona', variable: 'JNKPercona_token')]) {
        sh """
            # sudo is needed for better node recovery after compilation failure
            # if building failed on compilation stage directory will have files owned by docker user
            sudo git reset --hard
            sudo git clean -xdf || :
            sudo rm -rf sources

            # Ensure WORK_DIR is really clean (helps with re-runs / retries).
            sudo rm -rf ${WORK_DIR}
            ./local/checkout
        """
    }
}

void build(String SCRIPT) {
    timeout(time: 180, unit: 'MINUTES')  {
        withCredentials([[$class: 'AmazonWebServicesCredentialsBinding', accessKeyVariable: 'AWS_ACCESS_KEY_ID', credentialsId: AWS_CREDENTIALS_ID, secretKeyVariable: 'AWS_SECRET_ACCESS_KEY']]) {
            sh """#!/bin/bash
                set -euo pipefail
                aws ecr-public get-login-password --region us-east-1 | docker login -u AWS --password-stdin public.ecr.aws/e7j3v3n0

                sg docker -c '
                    if docker ps -q | grep -q .; then
                        docker ps -q | xargs docker stop --time 1 || :
                    fi

                    eval USE_CCACHE=${env.USE_CCACHE} CCACHE_MAXSIZE=${env.CCACHE_MAXSIZE} KEEP_BUILD=yes ${SCRIPT} ${DOCKER_OS} ${WORKSPACE}/${WORK_DIR}
                ' 2>&1 | tee build.log

                echo "Archive build log: \$(date -u '+%s')"
                sed -i -e '
                    s^/tmp/ps/^sources/^;
                    s^/tmp/results/^sources/^;
                    s^/xz/src/build_lzma/^/third_party/xz-4.999.9beta/^;
                ' build.log
                gzip build.log
            """
        }
    }  // timeout
}

def getServerVersion() {
    echo 'Trying to get the server version'

    def versionFile = "${WORKSPACE}/VERSION-${BUILD_NUMBER}"

    withCredentials([string(credentialsId: 'JNKPercona', variable: 'JNKPercona_token')]) {
    withEnv(["VERSION_FILE=${versionFile}"]) {
        sh '''#!/bin/bash
            set -xe

            # import github_curl(), apt_get_retry(), yum_retry() from utils.inc.sh
            source ./local/utils.inc.sh

            if [[ $USE_PR == "true" ]]; then
                if [ -f /usr/bin/yum ]; then
                    yum_retry makecache
                    yum_retry -y install jq
                else
                    apt_get_retry update
                    apt_get_retry install -y jq
                fi

                GIT_REPO=$(github_curl -s https://api.github.com/repos/percona/percona-server/pulls/$BRANCH | jq -r '.head.repo.html_url')
                BRANCH=$(github_curl -s https://api.github.com/repos/percona/percona-server/pulls/$BRANCH | jq -r '.head.ref')
            fi

            # Drop a trailing slash: "repo/" + "/${BRANCH}/..." gives a "//" raw URL that GitHub 307-redirects
            GIT_REPO_LINK=${GIT_REPO%/}
            RAW_VERSION_LINK=$(echo ${GIT_REPO_LINK%.git} | sed -e "s:github.com:raw.githubusercontent.com:g")

            for FNAME in MYSQL_VERSION VERSION; do
                if github_curl -fsSL -o ${VERSION_FILE} ${RAW_VERSION_LINK}/${BRANCH}/${FNAME} && [[ -s ${VERSION_FILE} ]]; then
                    echo "Downloaded ${FNAME}"
                    break
                fi
                echo "Skipping ${FNAME}"
                rm -f ${VERSION_FILE}
            done
         '''
    }} // withEnv, withCredentials

    if (!fileExists(versionFile) || readFile(versionFile).trim().isEmpty()) {
        error("Neither MYSQL_VERSION nor VERSION could be downloaded")
    }

    def serverVersion = sh(
        script: """#!/bin/bash
            source "${versionFile}"
            rm -f "${versionFile}"
            echo "\${MYSQL_VERSION_MAJOR}.\${MYSQL_VERSION_MINOR}.\${MYSQL_VERSION_PATCH}\${MYSQL_VERSION_EXTRA}"
        """,
        returnStdout: true
    ).trim()

    return serverVersion
}

void setupTestSuitesSplit() {
    withCredentials([string(credentialsId: 'JNKPercona', variable: 'JNKPercona_token')]) {
    withEnv(["SERVER_VERSION=${SERVER_VERSION}"]) {
    sh '''#!/bin/bash
        set -xe

        if [[ "${FULL_MTR}" == "yes" ]]; then
            # import github_curl(), check_suites() from utils.inc.sh; check_suites() may be overwritten in suites-groups.sh
            source ./local/utils.inc.sh

            # Try to get suites split from PS repo. If not present, fallback to hardcoded.
            # Drop a trailing slash: "repo/" + "/${BRANCH}/..." gives a "//" raw URL that GitHub 307-redirects
            GIT_REPO_LINK=${GIT_REPO%/}
            RAW_VERSION_LINK=$(echo ${GIT_REPO_LINK%.git} | sed -e "s:github.com:raw.githubusercontent.com:g")

            IGNORE_INCONSISTENCY=0
            if github_curl -fsSL ${RAW_VERSION_LINK}/${BRANCH}/mysql-test/suites-groups.sh -o ${WORKSPACE}/suites-groups.sh; then
                echo "Using custom MTR suites split"
            else
                # The given branch does not contain customized suites-groups.sh file. Use default configuration.
                echo "Using pipeline built-in MTR suites split"
                cp ./jenkins/suites-groups.sh ${WORKSPACE}/suites-groups.sh
            fi
            github_curl -fsSL ${RAW_VERSION_LINK}/${BRANCH}/mysql-test/mysql-test-run.pl -o ${WORKSPACE}/mysql-test-run.pl
            grep -q opt_only_big_test ${WORKSPACE}/mysql-test-run.pl || { echo "ERROR: Parallel MTRs require server that supports --only-big-test"; exit 1; }

            # Check if split contain all suites
            chmod +x ${WORKSPACE}/suites-groups.sh
            set +e
            echo "Check if suites list is consistent with the one specified in mysql-test-run.pl"
            source ${WORKSPACE}/suites-groups.sh
            echo "IGNORE_INCONSISTENCY=${IGNORE_INCONSISTENCY}"
            if [[ "${ANALYZER_OPTS}" == *"-DWITH_VALGRIND=ON"* ]]; then
                set_suites Valgrind ${SERVER_VERSION}
            else
                set_suites ${CMAKE_BUILD_TYPE} ${SERVER_VERSION}
            fi
            set +x
            check_suites ${WORKSPACE}/mysql-test-run.pl ${SERVER_VERSION}
            CHECK_RESULT=$?
            set -xe
            echo "CHECK_RESULT: ${CHECK_RESULT}"
            # Fail only if this is built-in split.
            if [[ ${IGNORE_INCONSISTENCY} -eq 0 ]] && [[ ${CHECK_RESULT} -ne 0 ]]; then
                echo "Default MTR split is inconsistent. Exiting."
                exit 1
            fi

            echo ${WORKER_1_MTR_SUITES} > ${WORKSPACE}/worker_1.suites
            echo ${WORKER_2_MTR_SUITES} > ${WORKSPACE}/worker_2.suites
            echo ${WORKER_3_MTR_SUITES} > ${WORKSPACE}/worker_3.suites
            echo ${WORKER_4_MTR_SUITES} > ${WORKSPACE}/worker_4.suites
            echo ${WORKER_5_MTR_SUITES} > ${WORKSPACE}/worker_5.suites
            echo ${WORKER_6_MTR_SUITES} > ${WORKSPACE}/worker_6.suites
            echo ${WORKER_7_MTR_SUITES} > ${WORKSPACE}/worker_7.suites
            echo ${WORKER_8_MTR_SUITES} > ${WORKSPACE}/worker_8.suites
        fi
    '''
    } // withEnv
    } // withCredentials

    script {
        if (env.FULL_MTR == 'yes') {
            env.WORKER_1_MTR_SUITES = sh(returnStdout: true, script: "cat ${WORKSPACE}/worker_1.suites").trim()
            env.WORKER_2_MTR_SUITES = sh(returnStdout: true, script: "cat ${WORKSPACE}/worker_2.suites").trim()
            env.WORKER_3_MTR_SUITES = sh(returnStdout: true, script: "cat ${WORKSPACE}/worker_3.suites").trim()
            env.WORKER_4_MTR_SUITES = sh(returnStdout: true, script: "cat ${WORKSPACE}/worker_4.suites").trim()
            env.WORKER_5_MTR_SUITES = sh(returnStdout: true, script: "cat ${WORKSPACE}/worker_5.suites").trim()
            env.WORKER_6_MTR_SUITES = sh(returnStdout: true, script: "cat ${WORKSPACE}/worker_6.suites").trim()
            env.WORKER_7_MTR_SUITES = sh(returnStdout: true, script: "cat ${WORKSPACE}/worker_7.suites").trim()
            env.WORKER_8_MTR_SUITES = sh(returnStdout: true, script: "cat ${WORKSPACE}/worker_8.suites").trim()
        } else if (env.FULL_MTR == 'skip_mtr') {
            // It is possible that values are fetched from
            // suites-groups.sh file. Clean them.
            echo 'MTR execution skip requested!'
            env.WORKER_1_MTR_SUITES = ''
            env.WORKER_2_MTR_SUITES = ''
            env.WORKER_3_MTR_SUITES = ''
            env.WORKER_4_MTR_SUITES = ''
            env.WORKER_5_MTR_SUITES = ''
            env.WORKER_6_MTR_SUITES = ''
            env.WORKER_7_MTR_SUITES = ''
            env.WORKER_8_MTR_SUITES = ''
            env.CI_FS_MTR = 'no'
            env.WITH_PS_PROTOCOL = 'no'
            env.KEYRING_VAULT_MTR = 'no'
            env.KEYRING_KMIP_MTR = 'no'
        }

        echo "WORKER_1_MTR_SUITES: ${env.WORKER_1_MTR_SUITES}"
        echo "WORKER_2_MTR_SUITES: ${env.WORKER_2_MTR_SUITES}"
        echo "WORKER_3_MTR_SUITES: ${env.WORKER_3_MTR_SUITES}"
        echo "WORKER_4_MTR_SUITES: ${env.WORKER_4_MTR_SUITES}"
        echo "WORKER_5_MTR_SUITES: ${env.WORKER_5_MTR_SUITES}"
        echo "WORKER_6_MTR_SUITES: ${env.WORKER_6_MTR_SUITES}"
        echo "WORKER_7_MTR_SUITES: ${env.WORKER_7_MTR_SUITES}"
        echo "WORKER_8_MTR_SUITES: ${env.WORKER_8_MTR_SUITES}"
    }
}

void triggerAbortedTestWorkersRerun() {
    script {
        if (env.ALLOW_ABORTED_WORKERS_RERUN == 'true') {
            echo "allow aborted reruns ${env.ALLOW_ABORTED_WORKERS_RERUN}"
            echo "WORKER_1_ABORTED: ${WORKER_ABORTED[1]}"
            echo "WORKER_2_ABORTED: ${WORKER_ABORTED[2]}"
            echo "WORKER_3_ABORTED: ${WORKER_ABORTED[3]}"
            echo "WORKER_4_ABORTED: ${WORKER_ABORTED[4]}"
            echo "WORKER_5_ABORTED: ${WORKER_ABORTED[5]}"
            echo "WORKER_6_ABORTED: ${WORKER_ABORTED[6]}"
            echo "WORKER_7_ABORTED: ${WORKER_ABORTED[7]}"
            echo "WORKER_8_ABORTED: ${WORKER_ABORTED[8]}"
            def rerunNeeded = false
            def WORKER_1_RERUN_SUITES = ''
            def WORKER_2_RERUN_SUITES = ''
            def WORKER_3_RERUN_SUITES = ''
            def WORKER_4_RERUN_SUITES = ''
            def WORKER_5_RERUN_SUITES = ''
            def WORKER_6_RERUN_SUITES = ''
            def WORKER_7_RERUN_SUITES = ''
            def WORKER_8_RERUN_SUITES = ''

            if (WORKER_ABORTED[1]) {
                echo 'rerun worker 1'
                WORKER_1_RERUN_SUITES = env.WORKER_1_MTR_SUITES
                rerunNeeded = true
            } else {
                // The specials only run on worker 1; don't re-run them if it finished.
                env.CI_FS_MTR = 'no'
                env.KEYRING_VAULT_MTR = 'no'
                env.WITH_PS_PROTOCOL = 'no'
                env.KEYRING_KMIP_MTR = 'no'
            }
            if (WORKER_ABORTED[2]) {
                echo 'rerun worker 2'
                WORKER_2_RERUN_SUITES = env.WORKER_2_MTR_SUITES
                rerunNeeded = true
            }
            if (WORKER_ABORTED[3]) {
                echo 'rerun worker 3'
                WORKER_3_RERUN_SUITES = env.WORKER_3_MTR_SUITES
                rerunNeeded = true
            }
            if (WORKER_ABORTED[4]) {
                echo 'rerun worker 4'
                WORKER_4_RERUN_SUITES = env.WORKER_4_MTR_SUITES
                rerunNeeded = true
            }
            if (WORKER_ABORTED[5]) {
                echo 'rerun worker 5'
                WORKER_5_RERUN_SUITES = env.WORKER_5_MTR_SUITES
                rerunNeeded = true
            }
            if (WORKER_ABORTED[6]) {
                echo 'rerun worker 6'
                WORKER_6_RERUN_SUITES = env.WORKER_6_MTR_SUITES
                rerunNeeded = true
            }
            if (WORKER_ABORTED[7]) {
                echo 'rerun worker 7'
                WORKER_7_RERUN_SUITES = env.WORKER_7_MTR_SUITES
                rerunNeeded = true
            }
            if (WORKER_ABORTED[8]) {
                echo 'rerun worker 8'
                WORKER_8_RERUN_SUITES = env.WORKER_8_MTR_SUITES
                rerunNeeded = true
            }

            echo "rerun needed: $rerunNeeded"
            if (rerunNeeded) {
                echo 'restarting aborted workers'
                build job: "${env.PIPELINE_NAME}",
                wait: false,
                parameters: [
                    string(name:'BUILD_NUMBER_BINARIES', value: BUILD_NUMBER_BINARIES_FOR_RERUN),
                    string(name:'GIT_REPO', value: env.GIT_REPO),
                    string(name:'BRANCH', value: env.BRANCH),
                    string(name:'DOCKER_OS', value: env.DOCKER_OS),
                    string(name:'ARCH', value: env.ARCH),
                    string(name:'JOB_CMAKE', value: env.JOB_CMAKE),
                    string(name:'COMPILER', value: env.COMPILER),
                    string(name:'CMAKE_BUILD_TYPE', value: env.CMAKE_BUILD_TYPE),
                    string(name:'ANALYZER_OPTS', value: env.ANALYZER_OPTS),
                            string(name:'WITH_ROCKSDB', value: env.WITH_ROCKSDB),
                            string(name:'WITH_ROUTER', value: env.WITH_ROUTER),
                            string(name:'WITH_MYSQLX', value: env.WITH_MYSQLX),
                            string(name:'WITH_JS_LANG', value: env.WITH_JS_LANG),
                    string(name:'CMAKE_OPTS', value: env.CMAKE_OPTS),
                    string(name:'MAKE_OPTS', value: env.MAKE_OPTS),
                    string(name:'MTR_ARGS', value: env.MTR_ARGS),
                    string(name:'CI_FS_MTR', value: env.CI_FS_MTR),
                    string(name:'WITH_PS_PROTOCOL', value: env.WITH_PS_PROTOCOL),
                    string(name:'GALERA_PARALLEL_RUN', value: env.GALERA_PARALLEL_RUN),
                            string(name:'MTR_REPEAT', value: env.MTR_REPEAT),
                            string(name:'KEYRING_VAULT_MTR', value: env.KEYRING_VAULT_MTR),
                            string(name:'KEYRING_VAULT_V1_VERSION', value: env.KEYRING_VAULT_V1_VERSION),
                            string(name:'KEYRING_VAULT_V2_VERSION', value: env.KEYRING_VAULT_V2_VERSION),
                            string(name:'KEYRING_KMIP_MTR', value: env.KEYRING_KMIP_MTR),
                            string(name:'CLOUD', value: env.CLOUD),
                            string(name:'USE_CCACHE', value: env.USE_CCACHE ?: 'yes'),
                    string(name:'FULL_MTR', value:'no'),
                    string(name:'WORKER_1_MTR_SUITES', value: WORKER_1_RERUN_SUITES),
                    string(name:'WORKER_2_MTR_SUITES', value: WORKER_2_RERUN_SUITES),
                    string(name:'WORKER_3_MTR_SUITES', value: WORKER_3_RERUN_SUITES),
                    string(name:'WORKER_4_MTR_SUITES', value: WORKER_4_RERUN_SUITES),
                    string(name:'WORKER_5_MTR_SUITES', value: WORKER_5_RERUN_SUITES),
                    string(name:'WORKER_6_MTR_SUITES', value: WORKER_6_RERUN_SUITES),
                    string(name:'WORKER_7_MTR_SUITES', value: WORKER_7_RERUN_SUITES),
                    string(name:'WORKER_8_MTR_SUITES', value: WORKER_8_RERUN_SUITES),
                    string(name:'MTR_STANDALONE_TESTS', value: MTR_STANDALONE_TESTS),
                    string(name:'MTR_STANDALONE_TESTS_PARALLEL', value: MTR_STANDALONE_TESTS_PARALLEL),
                    booleanParam(name: 'ALLOW_ABORTED_WORKERS_RERUN', value: false),
                    string(name:'CUSTOM_BUILD_NAME', value: "${BUILD_TRIGGER_BY} ${env.CUSTOM_BUILD_NAME} (${BUILD_NUMBER} retry)")
                ]
            }
        }  // env.ALLOW_ABORTED_WORKERS_RERUN
    }
}

// functions end here

if ( (params.ANALYZER_OPTS.contains('-DWITH_ASAN=ON')) ||
    (params.ANALYZER_OPTS.contains('-DWITH_UBSAN=ON')) ) {
    PIPELINE_TIMEOUT = 48
    }

if (params.ANALYZER_OPTS.contains('-DWITH_VALGRIND=ON')) {
    PIPELINE_TIMEOUT = 144
}

// Not @NonCPS: slackUserIdFromEmail is a pipeline step. Returns null when not found.
def fetchSlackUserId(email) {
    try {
        echo "Fetching Slack User ID for email: ${email}"
        return slackUserIdFromEmail(email)?.toString()
    } catch (Exception e) {
        echo "Error fetching Slack User ID for email '${email}': ${e.message}"
        return null
    }
}

@NonCPS
def getUserEmail(userId) {
    try {
        def user = hudson.model.User.get(userId)
        return user?.getProperty(hudson.tasks.Mailer.UserProperty)?.address ?: 'No Email Found'
    } catch (Exception e) {
        echo "Failed to fetch email for User ID '${userId}': ${e.message}"
        return 'No Email Found'
    }
}

def notifySlack(status, color, customMessage) {
    script {
        try {
            def userId = params.LAUNCHER_USER_ID?.trim() ? params.LAUNCHER_USER_ID : currentBuild.rawBuild.getCause(hudson.model.Cause$UserIdCause)?.userId ?: 'System'
            def email = getUserEmail(userId)
            def slackUserId = fetchSlackUserId(email)
            def slackMention = slackUserId ? "<@${slackUserId}>" : 'no Slack user'

            echo "User ID: ${userId}"
            echo "Email: ${email}"
            echo "Slack User ID: ${slackUserId}"

            // Replace placeholders in the custom message
            def message = customMessage
                .replace('{status}', status)
                .replace('{userId}', userId)
                .replace('{email}', email)
                .replace('<@{slackUserId}>', slackMention)
                .replace('{jobName}', "<${env.BUILD_URL}|${env.JOB_NAME} #${env.BUILD_NUMBER}>")

            slackSend botUser: true,
                channel: "#${env.SLACK_CHANNEL}",
                color: color,
                message: message
        } catch (Exception e) {
            echo "Slack notification failed: ${e.message}"
        }
    }
}

// PS-11179: route via resolveArmWorker for automatic Hetzner -> AWS Graviton
// fallback when CLOUD=auto and Hetzner ARM (CAX) capacity is unhealthy. The
// resolver's hetznerLabel/awsLabel defaults match the MTR sizing one-to-one
// (docker-aarch64/docker-x64 on Hetzner, docker-32gb-aarch64/docker-32gb on
// AWS), so explicit {Hetzner, AWS, epyc9654} callers see no behaviour change.
// Unknown CLOUD values now flow through the resolver's auto-routing rather
// than the old silent-AWS fallback; choice-param validation enforces the
// list at every form/REST entry point so this is reachable only via auto.
def resolved = resolveArmWorker(cloud: params.CLOUD, arch: params.ARCH)
LABEL        = resolved?.label
MICRO_LABEL  = resolved?.microLabel
CLOUD_CHOSEN = resolved?.cloudChosen
resolved     = null  // drop map reference for CPS friendliness
if (!LABEL || !MICRO_LABEL || !CLOUD_CHOSEN) {
    error("resolveArmWorker returned invalid result (or null): " +
          "LABEL=${LABEL} MICRO_LABEL=${MICRO_LABEL} CLOUD_CHOSEN=${CLOUD_CHOSEN}")
}

pipeline {
    agent {
        label MICRO_LABEL
    }
    options {
        skipDefaultCheckout()
        skipStagesAfterUnstable()
        timeout(time: 6, unit: 'DAYS')
        buildDiscarder(logRotator(numToKeepStr: '200', artifactNumToKeepStr: '200'))
    }
    stages {
        stage('Prepare') {
            steps {
                script {
                    copyArtifactPermission(env.PIPELINE_NAME)
                    echo "PIPELINE_NAME = ${env.PIPELINE_NAME}"
                    echo "NODE_NAME = ${env.NODE_NAME}"
                    echo "JENKINS_URL = ${env.JENKINS_URL}"
                    echo "JENKINS_SCRIPTS_BRANCH: $JENKINS_SCRIPTS_BRANCH"
                    echo "JENKINS_SCRIPTS_REPO: $JENKINS_SCRIPTS_REPO"
                    echo "Using instances from cloud ${CLOUD_CHOSEN} (requested CLOUD=${params.CLOUD}) with LABEL ${LABEL} for build and test stages"

                    def jenkinsUrl = env.JENKINS_URL
                    if (jenkinsUrl.startsWith('https://ps80.cd.percona.com/')) {
                        AWS_CREDENTIALS_ID = 'c8b933cd-b8ca-41d5-b639-33fe763d3f68' // ps80.cd.percona.com
                        VAULT_V1_DEV_ROOT_TOKEN = 'VAULT_V1_DEV_ROOT_TOKEN'
                        VAULT_V2_DEV_ROOT_TOKEN = 'VAULT_V2_DEV_ROOT_TOKEN'
                    } else {
                        AWS_CREDENTIALS_ID = '10ee734d-bbd1-4b4b-a611-5a2765ef9d47' // ps57.cd.percona.com
                        VAULT_V1_DEV_ROOT_TOKEN = 'VAULT_V1_DEV_TOKEN'
                        VAULT_V2_DEV_ROOT_TOKEN = 'VAULT_V2_DEV_TOKEN'
                    }
                }
                git branch: JENKINS_SCRIPTS_BRANCH, credentialsId: 'JNKPercona-git', url: JENKINS_SCRIPTS_REPO

                script {
                    // A build can have no cause at all (Replay, or the EC2 Fleet
                    // plugin's task resubmit); indexing [0] then throws an NPE.
                    def userCause = currentBuild.getBuildCauses('hudson.model.Cause$UserIdCause')
                    BUILD_TRIGGER_BY = userCause ? " (${userCause[0].userId})" : ' '

                    currentBuild.displayName = "${BUILD_NUMBER} ${CMAKE_BUILD_TYPE}/${DOCKER_OS}/${ARCH}${BUILD_TRIGGER_BY} ${CUSTOM_BUILD_NAME}"
                }

                sh 'echo Prepare: \$(date -u "+%s")'

                script {
                    try {
                        SERVER_VERSION = getServerVersion()
                        echo "Extracted SERVER_VERSION: ${SERVER_VERSION}"
                    } catch (Exception e) {
                        error("Failed to extract server version: ${e.message}")
                    }
                }
                script {
                    try {
                        setupTestSuitesSplit()

                        env.BUILD_TAG_BINARIES = "jenkins-${env.JOB_NAME}-${env.BUILD_NUMBER_BINARIES}"
                        BUILD_NUMBER_BINARIES_FOR_RERUN = env.BUILD_NUMBER_BINARIES
                        sh 'printenv'
                    } catch (Exception e) {
                        error("Failed to setup test suites split: ${e.message}")
                    }
                }
            }
        }
        stage('Wait for instance') {
            agent { label LABEL }
            stages {
                stage('Build') {
                    when { expression { env.BUILD_NUMBER_BINARIES == '' } }
                    steps {
                        script {
                            echo "NODE_NAME = ${env.NODE_NAME}"
                            echo "JENKINS_SCRIPTS_BRANCH: $JENKINS_SCRIPTS_BRANCH"
                            echo "JENKINS_SCRIPTS_REPO: $JENKINS_SCRIPTS_REPO"
                        }
                        git branch: JENKINS_SCRIPTS_BRANCH, credentialsId: 'JNKPercona-git', url: JENKINS_SCRIPTS_REPO

                        script {
                            try {
                                checkoutSources()
                            } catch (Exception e) {
                                error("Failed to checkout sources: ${e.message}")
                            }
                        }

                        script {
                            // Set ccache size as environment variable
                            env.CCACHE_MAXSIZE = CCACHE_MAXSIZE

                            // Normalize USE_CCACHE: default to 'yes' if param is missing (PKG-1279)
                            env.USE_CCACHE = params.USE_CCACHE ?: 'yes'
                            // Only public repositories share the ccache archive. Unknown repositories count as private.
                            env.REPO_IS_PUBLIC = repoIsPublic(params.GIT_REPO) ? 'yes' : 'no'
                            if (env.REPO_IS_PUBLIC != 'yes') {
                                env.USE_CCACHE = 'no'
                            }
                            
                            // Set BUILD_PARAMS_TYPE based on ANALYZER_OPTS
                            if (env.ANALYZER_OPTS) {
                                if (env.ANALYZER_OPTS.contains('ASAN')) {
                                    env.BUILD_PARAMS_TYPE = 'asan'
                                } else if (env.ANALYZER_OPTS.contains('VALGRIND')) {
                                    env.BUILD_PARAMS_TYPE = 'valgrind'
                                } else if (env.ANALYZER_OPTS.contains('UBSAN')) {
                                    env.BUILD_PARAMS_TYPE = 'ubsan'
                                } else if (env.ANALYZER_OPTS.contains('MSAN')) {
                                    env.BUILD_PARAMS_TYPE = 'msan'
                                } else {
                                    env.BUILD_PARAMS_TYPE = 'standard'
                                }
                            } else {
                                env.BUILD_PARAMS_TYPE = 'standard'
                            }

                            // Extract compiler version for ccache key
                            def CC_COMPILER = env.CC ?: 'gcc'

                            env.COMPILER_VERSION = sh(returnStdout: true, script: """#!/bin/bash
                                COMPILER="${CC_COMPILER}"
                                if [[ "\$COMPILER" == *"clang"* ]]; then
                                    \$COMPILER --version | grep -o "clang version.*" | awk '{print \$3}'
                                else
                                    # For gcc, use -v to get consistent version format
                                    \$COMPILER -v 2>&1 | tail -1 | awk '{print \$3}'
                                fi || echo ''
                            """).trim()

                            // Create TOOLSET variable combining compiler and version
                            if ("${CC_COMPILER}".contains('clang')) {
                                env.TOOLSET = "clang-${env.COMPILER_VERSION}"
                            } else {
                                env.TOOLSET = "gcc-${env.COMPILER_VERSION}"
                            }

                            echo "COMPILER: ${env.COMPILER}"
                            echo "CC_COMPILER: ${CC_COMPILER}"
                            echo "COMPILER_VERSION: ${env.COMPILER_VERSION}"
                            echo "TOOLSET: ${env.TOOLSET}"
                        }

                        // Download ccache using shared library
                        ccacheDownload([
                            awsCredentialsId: CLOUD_CHOSEN == 'Hetzner' ? 'HTZ_STASH' : AWS_CREDENTIALS_ID,
                            buildParamsType: env.BUILD_PARAMS_TYPE,
                            cloud: CLOUD_CHOSEN,
                            cmakeBuildType: env.CMAKE_BUILD_TYPE,
                            dockerOs: (env.ARCH == 'aarch64') ? env.DOCKER_OS + '-aarch64' : env.DOCKER_OS,
                            forceCacheMiss: env.FORCE_CACHE_MISS == 'true',
                            projectName: 'percona-server-public',
                            serverVersion: SERVER_VERSION,
                            s3Bucket: CLOUD_CHOSEN == 'Hetzner' ? 's3://percona-jenkins-artifactory/' : S3_ROOT_DIR + '/',
                            toolset: env.TOOLSET,
                            workspace: env.WORKSPACE
                        ])

                        script {
                            try {
                                build('./docker/run-build')
                            } catch (Exception e) {
                                error("Build failed, stopping pipeline and parallel workers.")
                            }
                        }

                        // Upload ccache using shared library
                        script {
                            // Determine retention days based on build type
                            def retentionDays = (env.BUILD_PARAMS_TYPE == 'asan' || env.BUILD_PARAMS_TYPE == 'valgrind') ?
                                CACHE_RETENTION_DAYS_SANITIZER : CACHE_RETENTION_DAYS_NORMAL

                            ccacheUpload([
                                awsCredentialsId: CLOUD_CHOSEN == 'Hetzner' ? 'HTZ_STASH' : AWS_CREDENTIALS_ID,
                                buildParamsType: env.BUILD_PARAMS_TYPE,
                                cacheRetentionDays: retentionDays,
                                cloud: CLOUD_CHOSEN,
                                cmakeBuildType: env.CMAKE_BUILD_TYPE,
                                dockerOs: (env.ARCH == 'aarch64') ? env.DOCKER_OS + '-aarch64' : env.DOCKER_OS,
                                projectName: 'percona-server-public',
                                serverVersion: SERVER_VERSION,
                                s3Bucket: CLOUD_CHOSEN == 'Hetzner' ? 's3://percona-jenkins-artifactory/' : S3_ROOT_DIR + '/',
                                toolset: env.TOOLSET,
                                workspace: env.WORKSPACE
                            ])
                        }

                        script {
                            boolean archive_public_url = false
                            BIN_FILE_NAME = sh(
                                script: "ls ${WORK_DIR}/*.tar.gz | head -1",
                                returnStdout: true
                            ).trim()
                            LOG_FILE_NAME = sh(
                                script: 'ls build.log.gz | head -1',
                                returnStdout: true
                            ).trim()
                            if (BIN_FILE_NAME != '') {
                                uploadFileToS3("$BIN_FILE_NAME", "$BUILD_TAG", 'binary.tar.gz')
                                sh "rm -f $BIN_FILE_NAME"
                                appendDownloadLink('binary   ', "${BUILD_TAG}/binary.tar.gz")
                                archive_public_url = true
                            } else {
                                error('Cannot find compiled archive')
                            }
                            if (LOG_FILE_NAME != '') {
                                uploadFileToS3("$LOG_FILE_NAME", "$BUILD_TAG", 'build.log.gz')
                                appendDownloadLink('build log', "${BUILD_TAG}/build.log.gz")
                                archive_public_url = true
                                archiveArtifacts 'build.log.gz'
                                sh '''
                                    gunzip build.log.gz
                                    echo "Additional artifacts:"
                                    ls | grep -xv "build.log\\|public_url" | xargs ls -l
                                '''
                                recordIssues enabledForFailure: true, tools: [gcc(pattern: 'build.log')]
                            } else {
                                echo 'Cannot find build log'
                            }

                            if (archive_public_url) {
                                archiveArtifacts 'public_url'
                            }

                            env.BUILD_TAG_BINARIES = env.BUILD_TAG
                            BUILD_NUMBER_BINARIES_FOR_RERUN = env.BUILD_NUMBER
                        }
                    }
                }
                stage('Test') {
                    parallel {
                        stage('Test 1') {
                            when {
                                beforeAgent true
                                expression { (env.WORKER_1_MTR_SUITES?.trim() || env.MTR_STANDALONE_TESTS?.trim() || env.CI_FS_MTR?.trim() == 'yes' || env.KEYRING_VAULT_MTR?.trim() == 'yes' || env.WITH_PS_PROTOCOL?.trim() == 'yes' || env.KEYRING_KMIP_MTR?.trim() == 'yes') }
                            }
                            // "Test 1" reuses the same instance as "Build" and inherits "sources" + "work/build" which are required for running unit tests
                            // agent { label LABEL }
                            steps {
                                doTestWorkerJob(1, "${WORKER_1_MTR_SUITES}", "${MTR_STANDALONE_TESTS}", true, env.CI_FS_MTR?.trim() == 'yes', env.KEYRING_VAULT_MTR?.trim() == 'yes', env.WITH_PS_PROTOCOL?.trim() == 'yes', env.KEYRING_KMIP_MTR?.trim() == 'yes')
                            }
                        }
                        stage('Test 2') {
                            when {
                                beforeAgent true
                                expression { (env.WORKER_2_MTR_SUITES?.trim()) }
                            }
                            options { retry(count: 2, conditions: [agent()]) }
                            agent { label LABEL }
                            steps {
                                doTestWorkerJob(2, "${WORKER_2_MTR_SUITES}")
                            }
                        }
                        stage('Test 3') {
                            when {
                                beforeAgent true
                                expression { (env.WORKER_3_MTR_SUITES?.trim()) }
                            }
                            options { retry(count: 2, conditions: [agent()]) }
                            agent { label LABEL }
                            steps {
                                doTestWorkerJob(3, "${WORKER_3_MTR_SUITES}")
                            }
                        }
                        stage('Test 4') {
                            when {
                                beforeAgent true
                                expression { (env.WORKER_4_MTR_SUITES?.trim()) }
                            }
                            options { retry(count: 2, conditions: [agent()]) }
                            agent { label LABEL }
                            steps {
                                doTestWorkerJob(4, "${WORKER_4_MTR_SUITES}")
                            }
                        }
                        stage('Test 5') {
                            when {
                                beforeAgent true
                                expression { (env.WORKER_5_MTR_SUITES?.trim()) }
                            }
                            options { retry(count: 2, conditions: [agent()]) }
                            agent { label LABEL }
                            steps {
                                doTestWorkerJob(5, "${WORKER_5_MTR_SUITES}")
                            }
                        }
                        stage('Test 6') {
                            when {
                                beforeAgent true
                                expression { (env.WORKER_6_MTR_SUITES?.trim()) }
                            }
                            options { retry(count: 2, conditions: [agent()]) }
                            agent { label LABEL }
                            steps {
                                doTestWorkerJob(6, "${WORKER_6_MTR_SUITES}")
                            }
                        }
                        stage('Test 7') {
                            when {
                                beforeAgent true
                                expression { (env.WORKER_7_MTR_SUITES?.trim()) }
                            }
                            options { retry(count: 2, conditions: [agent()]) }
                            agent { label LABEL }
                            steps {
                                doTestWorkerJob(7, "${WORKER_7_MTR_SUITES}")
                            }
                        }
                        stage('Test 8') {
                            when {
                                beforeAgent true
                                expression { (env.WORKER_8_MTR_SUITES?.trim()) }
                            }
                            options { retry(count: 2, conditions: [agent()]) }
                            agent { label LABEL }
                            steps {
                                doTestWorkerJob(8, "${WORKER_8_MTR_SUITES}")
                            }
                        }
                    }
                }
            }
        }
    }
    post {
        success {
            script {
                notifySlack(currentBuild.currentResult, '#36a64f', "[{jobName}]: is {status}! :rocket:\nStarted by {userId} ({email} / <@{slackUserId}>).\n${DOCKER_OS} ${ARCH} ${CMAKE_BUILD_TYPE}")
            }
        }
        failure {
            script {
                notifySlack(currentBuild.currentResult, '#36a64f', "[{jobName}]: has {status}! :face_with_peeking_eye:\nStarted by {userId} ({email} / <@{slackUserId}>).\n${DOCKER_OS} ${ARCH} ${CMAKE_BUILD_TYPE}")
            }
        }
        aborted {
            script {
                notifySlack(currentBuild.currentResult, '#36a64f', "[{jobName}]: has {status}! :axe:\nStarted by {userId} ({email} / <@{slackUserId}>).\n${DOCKER_OS} ${ARCH} ${CMAKE_BUILD_TYPE}")
            }
        }
        unstable {
            script {
                notifySlack(currentBuild.currentResult, '#36a64f', "[{jobName}]: is {status}! :warning:\nStarted by {userId} ({email} / <@{slackUserId}>).\n${DOCKER_OS} ${ARCH} ${CMAKE_BUILD_TYPE}")
            }
        }
        always {
            triggerAbortedTestWorkersRerun()
            echo "Finish: ${(long)(System.currentTimeMillis() / 1000)}"
        }
    }
}
