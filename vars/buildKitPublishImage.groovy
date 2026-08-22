#!/usr/bin/env groovy

def call(Map config = [:]) {

    def repository = config.repository ?: env.ECR_REPO_NAME
    def tag = config.tag ?: env.DOCKER_TAG
    def dockerfile = config.dockerfile ?: 'Dockerfile'
    def context = config.context ?: '.'
    def region = config.region ?: 'ap-south-1'
    def registry = config.registry ?: '762090442213.dkr.ecr.ap-south-1.amazonaws.com'
    def buildkitHost = config.buildkitHost ?: 'tcp://buildkit.jenkins.svc.cluster.local:1234'

    if (!repository) {
        error("ECR repository is not defined")
    }

    if (!tag) {
        error("Docker image tag is not defined")
    }

    def image = "${registry}/${repository}:${tag}"

    /*
     * The shared library is normally called after the application repository
     * has already been checked out on the current Jenkins agent.
     *
     * The podTemplate below creates a NEW Kubernetes pod with its own
     * workspace, so we stash the checked-out source before provisioning
     * that pod and restore it inside the BuildKit agent.
     */
    def stashName = "buildkit-source-${env.BUILD_TAG ?: env.BUILD_NUMBER ?: 'test'}"

    echo "BuildKit publish started"
    echo "Repository: ${repository}"
    echo "Tag: ${tag}"
    echo "Image: ${image}"
    echo "Dockerfile: ${dockerfile}"
    echo "Context: ${context}"
    echo "BuildKit: ${buildkitHost}"

    stage('Stash Build Context') {
        sh '''
            set -e

            echo "Current Jenkins workspace:"
            pwd

            echo "Source files:"
            ls -la

            test -f Dockerfile || {
                echo "Dockerfile not found in the original Jenkins workspace"
                exit 1
            }
        '''

        stash(
            name: stashName,
            includes: '**/*',
            useDefaultExcludes: true,
            allowEmpty: false
        )

        echo "Application source stashed as: ${stashName}"
    }

    podTemplate(
        serviceAccount: 'buildkit',
        containers: [
            containerTemplate(
                name: 'aws',
                image: 'amazon/aws-cli:2.27.63',
                command: 'sleep',
                args: '99d',
                ttyEnabled: true
            ),
            containerTemplate(
                name: 'buildctl',
                image: 'moby/buildkit:v0.26.1',
                command: 'sleep',
                args: '99d',
                ttyEnabled: true
            )
        ]
    ) {

        node(POD_LABEL) {

            try {

                stage('Restore Build Context') {
                    deleteDir()

                    unstash stashName

                    sh '''
                        set -e

                        echo "Restored workspace:"
                        pwd

                        echo "Workspace contents:"
                        ls -la

                        echo "Checking Dockerfile:"
                        test -f Dockerfile

                        ls -lh Dockerfile

                        echo "Build context restored successfully"
                    '''
                }

                stage('Verify IRSA') {
                    container('aws') {
                        sh '''
                            set -e

                            echo "AWS identity:"
                            aws sts get-caller-identity

                            echo "Testing ECR authorization:"

                            set +x
                            aws ecr get-login-password \
                                --region ap-south-1 \
                                > /tmp/ecr-token
                            set -e

                            test -s /tmp/ecr-token

                            echo "IRSA + ECR authorization works"
                        '''
                    }
                }

                stage('Create Docker Auth') {
                    container('aws') {
                        sh '''
                            set +x
                            set -e

                            mkdir -p "$WORKSPACE/.docker"

                            ECR_PASSWORD="$(aws ecr get-login-password \
                                --region ap-south-1)"

                            ECR_AUTH="$(printf 'AWS:%s' "$ECR_PASSWORD" \
                                | base64 \
                                | tr -d '\\n')"

                            cat > "$WORKSPACE/.docker/config.json" <<EOF
{
  "auths": {
    "762090442213.dkr.ecr.ap-south-1.amazonaws.com": {
      "auth": "$ECR_AUTH"
    }
  }
}
EOF

                            chmod 600 "$WORKSPACE/.docker/config.json"

                            test -s "$WORKSPACE/.docker/config.json"

                            echo "Docker authentication file created successfully"
                        '''
                    }
                }

                stage('Verify Shared Workspace') {
                    container('buildctl') {
                        sh '''
                            set -e

                            echo "WORKSPACE=$WORKSPACE"

                            test -f "$WORKSPACE/Dockerfile"
                            test -f "$WORKSPACE/.docker/config.json"

                            echo "Dockerfile FOUND"
                            echo "Docker authentication config FOUND"

                            echo "Workspace contents:"
                            ls -la "$WORKSPACE"
                        '''
                    }
                }

                stage('Verify BuildKit') {
                    container('buildctl') {
                        withEnv([
                            "DOCKER_CONFIG=${env.WORKSPACE}/.docker"
                        ]) {
                            sh """
                                set -e

                                echo "BuildKit host: ${buildkitHost}"
                                echo "DOCKER_CONFIG: \$DOCKER_CONFIG"

                                buildctl \\
                                    --addr ${buildkitHost} \\
                                    debug workers
                            """
                        }
                    }
                }

                stage('Build and Push') {
                    container('buildctl') {
                        withEnv([
                            "DOCKER_CONFIG=${env.WORKSPACE}/.docker"
                        ]) {
                            sh """
                                set -e

                                echo "DOCKER_CONFIG: \$DOCKER_CONFIG"
                                echo "Building and pushing:"
                                echo "${image}"

                                test -s "\$DOCKER_CONFIG/config.json"
                                test -f "${dockerfile}"

                                buildctl \\
                                    --addr ${buildkitHost} \\
                                    build \\
                                    --frontend dockerfile.v0 \\
                                    --local context=${context} \\
                                    --local dockerfile=${context} \\
                                    --output type=image,name=${image},push=true
                            """
                        }
                    }
                }

                echo "BuildKit publish completed successfully: ${image}"

            } finally {

                stage('Cleanup ECR Credentials') {
                    container('aws') {
                        sh '''
                            set +x

                            rm -f "$WORKSPACE/.docker/config.json"
                            rm -f /tmp/ecr-token

                            echo "Temporary ECR credentials removed"
                        '''
                    }
                }
            }
        }
    }
}

return this