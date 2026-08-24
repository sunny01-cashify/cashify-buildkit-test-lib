#!/usr/bin/env groovy

def call() {

    def stageRegistry = '762090442213.dkr.ecr.ap-south-1.amazonaws.com'

    def version = env.VERSION ?: 'v5'
    def dockerTag = env.DOCKER_TAG ?: '1.0.0-STAGE-SNAPSHOT'
    def repository = env.ECR_REPO_NAME ?: "ttl-pdd-${version}"

    echo "========================================"
    echo "ttl-pdd BuildKit integration test"
    echo "========================================"
    echo "Environment: STAGE"
    echo "Service: ttl-pdd"
    echo "Version: ${version}"
    echo "Docker tag: ${dockerTag}"
    echo "Repository: ${repository}"
    echo "Registry: ${stageRegistry}"

    buildKitPublishImage(
        context: '.',
        registry: stageRegistry,
        images: [
            [
                dockerfile: 'Dockerfile.app',
                image: "${stageRegistry}/${repository}:${dockerTag}",
                platform: 'linux/amd64'
            ],
            [
                dockerfile: 'Dockerfile.nginx',
                image: "${stageRegistry}/${repository}:nginx-${dockerTag}",
                platform: 'linux/amd64'
            ]
        ]
    )

    echo "ttl-pdd BuildKit integration test completed successfully"
}

return this
