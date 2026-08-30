#!/usr/bin/env groovy

def call() {

    def stageRegistry = '762090442213.dkr.ecr.ap-south-1.amazonaws.com'

    def version = env.VERSION ?: 'v5'

    def dockerTag = env.DOCKER_TAG ?: '1.0.0-STAGE-SNAPSHOT'

    def repository = env.ECR_REPO_NAME ?: "ttl-pdd-${version}"

    def appImage = "${stageRegistry}/${repository}:${dockerTag}"

    def nginxImage = "${stageRegistry}/${repository}:nginx-${dockerTag}"

    echo "========================================"
    echo "ttl-pdd BuildKit integration test"
    echo "========================================"
    echo "Environment: STAGE"
    echo "Service: ttl-pdd"
    echo "Version: ${version}"
    echo "Docker tag: ${dockerTag}"
    echo "Repository: ${repository}"
    echo "Registry: ${stageRegistry}"
    echo "Application image: ${appImage}"
    echo "Nginx image: ${nginxImage}"

    stage('Build and Push with BuildKit') {

        buildKitPublishImage(
            context: '.',
            registry: stageRegistry,
            images: [
                [
                    dockerfile: 'Dockerfile.app',
                    image: appImage,
                    platform: 'linux/amd64'
                ],
                [
                    dockerfile: 'Dockerfile.nginx',
                    image: nginxImage,
                    platform: 'linux/amd64'
                ]
            ]
        )
    }

    echo "BuildKit publish completed successfully"

    stage('Deploy to Kubernetes') {

        deployTtlPddTest(
            namespace: 'buildkit-test',
            deployment: 'buildkit-test',
            container: 'app',
            image: appImage
        )
    }

    echo "========================================"
    echo "ttl-pdd BuildKit end-to-end test completed successfully"
    echo "========================================"
}

return this
