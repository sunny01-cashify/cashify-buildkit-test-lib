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

    echo "BuildKit publish started"
    echo "Repository: ${repository}"
    echo "Tag: ${tag}"
    echo "Image: ${image}"
    echo "Dockerfile: ${dockerfile}"
    echo "Context: ${context}"
    echo "BuildKit: ${buildkitHost}"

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

                stage('Verify IRSA') {
                    container('aws') {
                        sh '''
                            set -eu

                            echo "AWS identity:"
                            aws sts get-caller-identity

                            echo "Testing ECR authorization:"

                            aws ecr get-login-password \
                                --region ap-south-1 \
                                > /tmp/ecr-token

                            test -s /tmp/ecr-token

                            echo "IRSA + ECR authorization works"
                        '''
                    }
                }

                stage('Create Docker Auth') {
                    container('aws') {
                        sh '''
                            set -eu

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
                            set -eu

                            echo "WORKSPACE=$WORKSPACE"

                            echo "Checking Docker config..."

                            if [ -f "$WORKSPACE/.docker/config.json" ]; then
                                echo "Docker config FOUND"
                                ls -l "$WORKSPACE/.docker/config.json"
                            else
                                echo "Docker config NOT FOUND"
                            fi
                        '''
                    }
                }

                stage('Verify Build Context') {
                    container('buildctl') {
                        sh '''
                            set -eu

                            echo "========================================"
                            echo "Build Context Verification"
                            echo "========================================"

                            echo "WORKSPACE:"
                            echo "$WORKSPACE"

                            echo ""
                            echo "Current directory:"
                            pwd

                            echo ""
                            echo "Workspace contents:"
                            ls -la "$WORKSPACE"

                            echo ""
                            echo "Dockerfile check:"

                            if [ -f "$WORKSPACE/Dockerfile" ]; then
                                echo "Dockerfile FOUND"
                                echo ""
                                echo "Dockerfile details:"
                                ls -lh "$WORKSPACE/Dockerfile"
                            else
                                echo "Dockerfile NOT FOUND"
                            fi

                            echo ""
                            echo "Docker config check:"

                            if [ -f "$WORKSPACE/.docker/config.json" ]; then
                                echo "Docker config FOUND"
                            else
                                echo "Docker config NOT FOUND"
                            fi

                            echo ""
                            echo "Files in workspace:"
                            find "$WORKSPACE" -maxdepth 2 -type f -print | sort || true

                            echo ""
                            echo "========================================"
                            echo "Build Context Verification Complete"
                            echo "========================================"
                        '''
                    }
                }

                stage('Verify BuildKit') {
                    container('buildctl') {
                        withEnv([
                            "DOCKER_CONFIG=${env.WORKSPACE}/.docker"
                        ]) {
                            sh """
                                set -eu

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
                                set -eu

                                echo "DOCKER_CONFIG: \$DOCKER_CONFIG"
                                echo "Building and pushing:"
                                echo "${image}"

                                test -s "\$DOCKER_CONFIG/config.json"

                                buildctl \\
                                    --addr ${buildkitHost} \\
                                    build \\
                                    --frontend dockerfile.v0 \\
                                    --local context=${context} \\
                                    --local dockerfile=. \\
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