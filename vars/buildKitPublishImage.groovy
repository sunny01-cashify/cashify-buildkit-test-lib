#!/usr/bin/env groovy

def call(Map config = [:]) {

    def region = config.region ?: 'ap-south-1'
    def registry = config.registry ?: '762090442213.dkr.ecr.ap-south-1.amazonaws.com'
    def buildkitHost = config.buildkitHost ?: 'tcp://buildkit.jenkins.svc.cluster.local:1234'

    def context = config.context ?: '.'
    def images = config.images ?: []

    if (!images) {
        error("At least one BuildKit image definition is required")
    }

    def stashName = "buildkit-source-${env.BUILD_TAG ?: env.BUILD_NUMBER ?: 'test'}"

    echo "BuildKit multi-image publish started"
    echo "Context: ${context}"
    echo "BuildKit: ${buildkitHost}"
    echo "Images requested: ${images.size()}"

    images.eachWithIndex { imageConfig, index ->

        if (!imageConfig.dockerfile) {
            error("Image ${index + 1}: dockerfile is required")
        }

        if (!imageConfig.image) {
            error("Image ${index + 1}: image is required")
        }

        echo "Image ${index + 1}"
        echo "  Dockerfile: ${imageConfig.dockerfile}"
        echo "  Image: ${imageConfig.image}"
        echo "  Platform: ${imageConfig.platform ?: 'linux/amd64'}"
    }

    /*
     * The application repository is checked out on the original Jenkins
     * agent. The BuildKit pod gets a different temporary workspace, so
     * transfer the source explicitly.
     */
    stage('Stash Build Context') {

        sh '''
            set -e

            echo "Original Jenkins workspace:"
            pwd

            echo "Workspace contents:"
            ls -la

            test -f Dockerfile.app || {
                echo "Dockerfile.app not found in original workspace"
                exit 1
            }

            test -f Dockerfile.nginx || {
                echo "Dockerfile.nginx not found in original workspace"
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

                        test -f Dockerfile.app
                        test -f Dockerfile.nginx

                        echo "Required Dockerfiles found"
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

                            test -f "$WORKSPACE/Dockerfile.app"
                            test -f "$WORKSPACE/Dockerfile.nginx"
                            test -f "$WORKSPACE/.docker/config.json"

                            echo "Dockerfile.app FOUND"
                            echo "Dockerfile.nginx FOUND"
                            echo "Docker authentication config FOUND"

                            echo "Workspace contents:"
                            ls -la "$WORKSPACE"
                        '''
                    }
                }

                stage('Verify BuildKit') {

                    container('buildctl') {

                        sh """
                            set -e

                            echo "BuildKit host: ${buildkitHost}"

                            buildctl \\
                                --addr ${buildkitHost} \\
                                debug workers
                        """
                    }
                }

                images.eachWithIndex { imageConfig, index ->

                    def dockerfile = imageConfig.dockerfile
                    def image = imageConfig.image
                    def platform = imageConfig.platform ?: 'linux/amd64'
                    def buildArgs = imageConfig.buildArgs ?: [:]

                    stage("Build and Push ${index + 1}: ${dockerfile}") {

                        container('buildctl') {

                            def buildArgFlags = ''

                            buildArgs.each { key, value ->
                                buildArgFlags += " --opt build-arg:${key}=${value}"
                            }

                            withEnv([
                                "DOCKER_CONFIG=${env.WORKSPACE}/.docker"
                            ]) {

                                sh """
                                    set -e

                                    echo "========================================"
                                    echo "BuildKit Image ${index + 1}"
                                    echo "========================================"
                                    echo "Dockerfile: ${dockerfile}"
                                    echo "Context: ${context}"
                                    echo "Platform: ${platform}"
                                    echo "Image: ${image}"

                                    test -s "\$DOCKER_CONFIG/config.json"
                                    test -f "${context}/${dockerfile}"

                                    buildctl \\
                                        --addr ${buildkitHost} \\
                                        build \\
                                        --frontend dockerfile.v0 \\
                                        --local context=${context} \\
                                        --local dockerfile=${context} \\
                                        --opt filename=${dockerfile} \\
                                        --opt platform=${platform} \\
                                        ${buildArgFlags} \\
                                        --output type=image,name=${image},push=true
                                """
                            }
                        }
                    }
                }

                echo "BuildKit multi-image publish completed successfully"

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

    echo "BuildKit multi-image publish completed"
}

return this