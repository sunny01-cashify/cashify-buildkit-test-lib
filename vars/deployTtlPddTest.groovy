#!/usr/bin/env groovy

def call(Map config = [:]) {

    def namespace = config.namespace ?: 'buildkit-test'
    def deployment = config.deployment ?: 'buildkit-test'
    def containerName = config.container ?: 'app'
    def image = config.image

    if (!image) {
        error('deployTtlPddTest: image is required')
    }

    echo "========================================"
    echo "Deploying ttl-pdd test workload"
    echo "========================================"
    echo "Namespace: ${namespace}"
    echo "Deployment: ${deployment}"
    echo "Container: ${containerName}"
    echo "Image: ${image}"

    podTemplate(
        namespace: namespace,
        serviceAccount: 'buildkit-test-deployer',
        containers: [
            containerTemplate(
                name: 'kubectl',
                image: 'alpine/k8s:1.30.0',
                command: 'sleep',
                args: '99d',
                ttyEnabled: true
            )
        ]
    ) {

        node(POD_LABEL) {

            try {

                container('kubectl') {

                    stage('Deploy to Kubernetes') {

                        sh """
                            set -e

                            echo "Kubernetes context:"
                            kubectl config current-context || true

                            echo "Updating deployment image..."
                            kubectl -n ${namespace} set image deployment/${deployment} \
                                ${containerName}=${image}

                            echo "Waiting for rollout..."
                            kubectl -n ${namespace} rollout status \
                                deployment/${deployment} \
                                --timeout=180s

                            echo "Deployment status:"
                            kubectl -n ${namespace} get deployment ${deployment}

                            echo "Pod status:"
                            kubectl -n ${namespace} get pods \
                                -l app=${deployment} \
                                -o wide
                        """
                    }
                }

            } finally {
                echo "Deployment agent completed"
            }
        }
    }

    echo "ttl-pdd test deployment completed successfully"
}

return this
