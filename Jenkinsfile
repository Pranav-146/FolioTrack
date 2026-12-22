// REFERENCE ONLY: this pipeline has never been run. CI runs on GitHub Actions (.github/workflows/ci.yml), and this
// file shows the same stages as a Jenkins declarative pipeline. To use it you'd need:
//   - an agent with Docker (the *IT tests start PostgreSQL with Testcontainers, and the last stage builds images),
//   - a JDK tool named 'temurin-25' and a NodeJS tool named 'node-22' (22.22.2 or later; see frontend/.nvmrc),
//   - the SonarQube Scanner plugin with a server named 'SonarCloud' holding the SONAR_TOKEN credential, plus a
//     SonarCloud webhook back to Jenkins for the quality gate.
// Like the GitHub workflow it builds images but never pushes them, and it deploys nothing.
pipeline {
    agent any

    tools {
        jdk 'temurin-25'
        nodejs 'node-22'
    }

    options {
        timestamps()
        timeout(time: 45, unit: 'MINUTES')
        disableConcurrentBuilds(abortPrevious: true)
    }

    stages {
        stage('Checkout') {
            steps {
                checkout scm
            }
        }

        stage('Backend build and tests') {
            steps {
                // Unit tests, Testcontainers integration tests, merged (unit + IT) and unit-only JaCoCo reports
                sh './mvnw -B verify'
            }
            post {
                always {
                    junit 'target/surefire-reports/*.xml, target/failsafe-reports/*.xml'
                    archiveArtifacts artifacts: 'target/site/jacoco/**, target/site/jacoco-unit/**', allowEmptyArchive: true
                }
            }
        }

        stage('Frontend tests and build') {
            steps {
                dir('frontend') {
                    // The workspace is the whole repo, so the money allowlist contract test can read the backend DTOs
                    sh 'npm ci --ignore-scripts'
                    sh 'npm test'
                    sh 'npm run build'
                    sh 'npm audit --audit-level=high'
                }
            }
        }

        stage('SonarCloud analysis') {
            steps {
                // Analyses the classes and the merged JaCoCo XML produced by the backend stage
                withSonarQubeEnv('SonarCloud') {
                    sh './mvnw -B sonar:sonar'
                }
            }
        }

        stage('Quality gate') {
            steps {
                // Waits for SonarCloud's webhook; a failed gate stops the pipeline before any image is built
                timeout(time: 5, unit: 'MINUTES') {
                    waitForQualityGate abortPipeline: true
                }
            }
        }

        stage('Docker build') {
            steps {
                // Both images (backend and nginx frontend); build only, nothing is pushed
                sh 'cp .env.example .env'
                sh 'docker compose build'
            }
        }
    }
}
