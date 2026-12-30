package dev.rsl.tools;

import dev.rsl.core.Blueprint;
import java.io.IOException;
import java.nio.file.*;
import java.util.Comparator;

/** The final archive name is the publication point for both path and ID readers. */
final class CandidatePublication implements AutoCloseable {
    private static final String PREFIX=".rsl-publish-", PENDING="blueprint.pending";
    private final Path staging, destination;
    final Path archive, files;

    CandidatePublication(Path destination) throws IOException {
        this.destination=destination;
        staging=Files.createTempDirectory(destination.getParent(),PREFIX);
        archive=Files.createFile(staging.resolve(PENDING));
        files=Files.createDirectory(staging.resolve("files"));
    }

    static Path published(Path file) throws IOException {
        if (!Files.isRegularFile(file)) throw new IOException("MISSING_CANDIDATE "+file);
        // A killed writer can leave both its finished archive and a nested ZIP workspace.
        for (Path dir=file.toRealPath().getParent();dir!=null && dir.getFileName()!=null;dir=dir.getParent())
            if (dir.getFileName().toString().startsWith(PREFIX) && Files.isRegularFile(dir.resolve(PENDING)))
                throw new IOException("UNPUBLISHED_CANDIDATE "+file);
        return file;
    }

    void commit(Path root,Path directory,Blueprint bp,Acceptance.Group spec) throws IOException {
        if (Files.exists(destination)) throw new FileAlreadyExistsException(destination.toString());
        if (spec!=null) Acceptance.register(root,spec);
        if (Files.notExists(directory)) Files.move(files,directory,StandardCopyOption.ATOMIC_MOVE);
        else try (var paths=Files.walk(files)) {
            for (var source:paths.filter(Files::isRegularFile).toList()) {
                var target=directory.resolve(files.relativize(source));
                Files.createDirectories(target.getParent());
                Files.move(source,target,StandardCopyOption.REPLACE_EXISTING);
            }
        }
        Acceptance.recordCandidate(root,bp,destination);
        Files.move(archive,destination,StandardCopyOption.ATOMIC_MOVE);
    }

    @Override public void close() throws IOException {
        try (var paths=Files.walk(staging)) {
            for (var path:paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
}
