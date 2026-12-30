package com.yorijori.community;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** V4의 검색 색인에 필요한 pg_bigm이 든 PostgreSQL. 로컬 compose와 같은 Dockerfile과 버전으로 이미지를 만든다. */
public final class PgBigmPostgres {

    private static final Path ROOT = Path.of("").toAbsolutePath().getParent();

    // 처음 한 번만 만든다. 이미지를 남겨 두어 다음 실행에서 다시 쓴다
    private static final ImageFromDockerfile IMAGE = image();

    private PgBigmPostgres() {
    }

    public static PostgreSQLContainer create() {
        PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:18")
                // 운영 설정(application.yml)의 datasource URL과 같이 community 스키마를 기본 경로로 둔다
                .withUrlParam("currentSchema", "community")
                .withCommand("postgres", "-c", "fsync=off", "-c", "shared_preload_libraries=pg_bigm");
        postgres.setImage(IMAGE);
        return postgres;
    }

    private static ImageFromDockerfile image() {
        Properties versions = new Properties();
        try (var reader = Files.newBufferedReader(ROOT.resolve("infra/local/versions.env"))) {
            versions.load(reader);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        ImageFromDockerfile image = new ImageFromDockerfile("yorijori-postgres-bigm-test", false)
                .withDockerfile(ROOT.resolve("docker/postgres/Dockerfile"));
        for (String name : new String[] {"POSTGRES_VERSION", "PG_BIGM_VERSION", "PG_BIGM_SHA256"}) {
            image.withBuildArg(name, versions.getProperty(name));
        }
        return image;
    }
}
