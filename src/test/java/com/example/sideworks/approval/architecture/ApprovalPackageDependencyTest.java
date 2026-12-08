package com.example.sideworks.approval.architecture;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * approval 패키지는 휴가(leave)·근태(attendance) 모듈을 참조하지 않는다.
 * 문서 종류별 처리는 {@code ApprovalDocumentHandler}를 구현해 등록하는 방향으로만 의존한다.
 */
class ApprovalPackageDependencyTest {

    private static final Path APPROVAL_SOURCES = Path.of("src/main/java/com/example/sideworks/approval");
    private static final List<String> FORBIDDEN = List.of("com.example.sideworks.leave", "com.example.sideworks.attendance");

    @Test
    void approvalDoesNotReferenceLeaveOrAttendance() throws IOException {
        assertThat(APPROVAL_SOURCES).isDirectory();
        try (Stream<Path> files = Files.walk(APPROVAL_SOURCES)) {
            List<String> violations = files.filter(path -> path.toString().endsWith(".java"))
                    .flatMap(path -> {
                        try {
                            String source = Files.readString(path);
                            return FORBIDDEN.stream().filter(source::contains).map(name -> path + " -> " + name);
                        } catch (IOException e) {
                            throw new IllegalStateException(e);
                        }
                    })
                    .toList();
            assertThat(violations).isEmpty();
        }
    }
}
