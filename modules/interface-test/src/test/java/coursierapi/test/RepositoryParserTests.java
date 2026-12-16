package coursierapi.test;

import coursierapi.MavenRepository;
import coursierapi.Repository;
import coursierapi.RepositoryParser;
import coursierapi.error.RepositoryParsingError;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class RepositoryParserTests {

    @Test
    public void single() {
        Repository repo = RepositoryParser.repository("central");
        assertNotNull(repo);
    }

    @Test(expected = IllegalArgumentException.class)
    public void singleInvalid() {
        RepositoryParser.repository("ivy:[unclosed");
    }

    @Test
    public void releasesOrSnapshotsOnly() {
        MavenRepository releasesOnly =
                (MavenRepository) RepositoryParser.repository("releases-only:https://repo.example.com/maven2");
        assertEquals("https://repo.example.com/maven2", releasesOnly.getBase());
        assertTrue(releasesOnly.getReleases());
        assertFalse(releasesOnly.getSnapshots());

        MavenRepository snapshotsOnly =
                (MavenRepository) RepositoryParser.repository("snapshots-only:https://repo.example.com/maven2");
        assertFalse(snapshotsOnly.getReleases());
        assertTrue(snapshotsOnly.getSnapshots());
    }

    @Test(expected = IllegalArgumentException.class)
    public void releasesOnlyIvy() {
        RepositoryParser.repository("releases-only:ivy2Local");
    }

    @Test
    public void batch() throws RepositoryParsingError {
        List<Repository> repos = RepositoryParser.repositories(Arrays.asList("central", "ivy2Local"));
        assertEquals(2, repos.size());
    }

    @Test
    public void batchInvalidIsCatchable() {
        RepositoryParsingError e = assertThrows(RepositoryParsingError.class, () ->
                RepositoryParser.repositories(Arrays.asList("ivy:[unclosed", "ivy:[alsoUnclosed")));
        assertEquals(2, e.getErrors().size());
    }
}
