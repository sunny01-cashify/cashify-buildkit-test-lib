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

            stage('Verify IRSA') {
                container('aws') {
                    sh """
                        set -eux

                        echo "AWS identity:"
                        aws sts get-caller-identity

                        echo "Testing ECR authorization:"
                        aws ecr get-login-password --region ${region} > /tmp/ecr-token

                        test -s /tmp/ecr-token

                        echo "ECR authentication token obtained successfully"
                    """
                }
            }

            stage('Configure ECR Authentication') {
                container('aws') {
                    sh """
                        set -eux

                        mkdir -p "\${WORKSPACE}/.docker"

                        ECR_PASSWORD="\$(aws ecr get-login-password --region ${region})"

                        ECR_AUTH="\$(printf 'AWS:%s' "\${ECR_PASSWORD}" | base64 | tr -d '\\n')"

                        cat > "\${WORKSPACE}/.docker/config.json" <<EOF
{
  "auths": {
    "${registry}": {
      "auth": "\${ECR_AUTH}"
    }
  }
}
EOF

                        test -s "\${WORKSPACE}/.docker/config.json"

                        echo "ECR Docker registry configuration created"
                    """
                }
            }

            stage('Verify BuildKit') {
                container('buildctl') {
                    withEnv(["DOCKER_CONFIG=${env.WORKSPACE}/.docker"]) {
                        sh """
                            set -eux

                            echo "BuildKit host: ${buildkitHost}"

                            buildctl \\
                                --addr ${buildkitHost} \\
                                debug workers
                        """
                    }
                }
            }

            stage('Build and Push') {
                container('buildctl') {
                    withEnv(["DOCKER_CONFIG=${env.WORKSPACE}/.docker"]) {
                        sh """
                            set -eux

                            echo "Building and pushing:"
                            echo "${image}"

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

            stage('Cleanup ECR Credentials') {
                container('aws') {
                    sh """
                        set +x

                        rm -f "\${WORKSPACE}/.docker/config.json"

                        echo "Temporary ECR credentials removed"
                    """
                }
            }
        }
    }

    echo "BuildKit publish completed: ${image}"
}

return this