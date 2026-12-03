ARG MAVEN_MIRROR_URL=https://repo.maven.apache.org/maven2
ARG PYTHON_IMAGE=python:3.11-slim-bookworm

FROM maven:3.9-eclipse-temurin-8 AS business-build
ARG MAVEN_MIRROR_URL
WORKDIR /build
COPY docker/maven-settings.xml /tmp/maven-settings.xml
COPY hm-dianping/pom.xml ./
COPY hm-dianping/src/main/ src/main/
COPY docker/business-application.yaml src/main/resources/application.yaml
RUN --mount=type=cache,target=/root/.m2/repository \
    mvn -B -ntp -s /tmp/maven-settings.xml -Dmaven.test.skip=true package

FROM eclipse-temurin:8-jre-jammy AS business
WORKDIR /app
RUN mkdir -p /var/lib/hmdp/imgs && chown -R 10001:10001 /var/lib/hmdp
COPY --from=business-build /build/target/hm-dianping-0.0.1-SNAPSHOT.jar app.jar
USER 10001:10001
EXPOSE 8081
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

FROM node:24-bookworm-slim AS frontend-build
WORKDIR /frontend
COPY support-service/frontend/package.json support-service/frontend/package-lock.json support-service/frontend/.npmrc ./
RUN --mount=type=cache,target=/root/.npm npm ci
COPY support-service/frontend/ ./
RUN npm run build

FROM maven:3.9-eclipse-temurin-21 AS support-build
ARG MAVEN_MIRROR_URL
WORKDIR /build
COPY docker/maven-settings.xml /tmp/maven-settings.xml
COPY support-service/pom.xml ./
COPY support-service/src/main/ src/main/
COPY --from=frontend-build /frontend/dist/ frontend/dist/
RUN --mount=type=cache,target=/root/.m2/repository \
    mvn -B -ntp -s /tmp/maven-settings.xml -Dmaven.test.skip=true package

FROM eclipse-temurin:21-jre-jammy AS support
WORKDIR /app
RUN mkdir -p /var/lib/hmdp-support && chown 10001:10001 /var/lib/hmdp-support
COPY --from=support-build /build/target/support-service-1.0.0-SNAPSHOT.jar app.jar
USER 10001:10001
EXPOSE 8091
ENTRYPOINT ["java", "-jar", "/app/app.jar"]

FROM nginx:1.29.7 AS web
WORKDIR /srv/h5
COPY --from=h5_source /*.html /favicon.ico ./
COPY --from=h5_source /css/ ./css/
COPY --from=h5_source /js/ ./js/
COPY --from=h5_source /imgs/ ./imgs/
COPY --from=frontend-build /frontend/dist/ ./support/
COPY docker/nginx.conf /etc/nginx/conf.d/default.conf
EXPOSE 80

FROM ${PYTHON_IMAGE} AS embedding
ARG TORCH_INDEX_URL=https://download.pytorch.org/whl/cpu
WORKDIR /app
ENV PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1
COPY support-service/embedding/requirements.txt ./
RUN --mount=type=cache,target=/root/.cache/pip python -m pip install --retries 3 --timeout 60 'torch==2.8.0+cpu' --index-url "$TORCH_INDEX_URL"
RUN --mount=type=cache,target=/root/.cache/pip \
    python -m pip install --retries 3 --timeout 60 -r requirements.txt
COPY support-service/embedding/rag_embeddings/ rag_embeddings/
COPY support-service/embedding/download_model.py support-service/embedding/download_reranker.py ./
USER 10001:10001
EXPOSE 8092
CMD ["python", "-m", "uvicorn", "rag_embeddings.api:app", "--host", "0.0.0.0", "--port", "8092", "--workers", "1"]
