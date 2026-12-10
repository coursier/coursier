package coursierapi;

import java.io.Serializable;
import java.util.Objects;

public final class MavenRepository implements Repository, Serializable {

    // The serialVersionUID of this class before it had the releases and snapshots settings. They are
    // stored inverted, so that repositories serialized back then deserialize as hosting both.
    private static final long serialVersionUID = -9126517849846990437L;

    private final String base;
    private Credentials credentials;
    private boolean releasesDisabled;
    private boolean snapshotsDisabled;


    private MavenRepository(String base) {
        this.base = base;
        this.credentials = null;
        this.releasesDisabled = false;
        this.snapshotsDisabled = false;
    }


    public static MavenRepository of(String base) {
        return new MavenRepository(base);
    }

    public static MavenRepository of(MavenRepository repository) {
        return new MavenRepository(repository.getBase())
                .withCredentials(repository.getCredentials())
                .withReleases(repository.getReleases())
                .withSnapshots(repository.getSnapshots());
    }


    @Override
    public boolean equals(Object obj) {
        if (this == obj)
            return true;
        if (obj instanceof MavenRepository) {
            MavenRepository other = (MavenRepository) obj;
            return this.base.equals(other.base) &&
                    Objects.equals(this.credentials, other.credentials) &&
                    this.releasesDisabled == other.releasesDisabled &&
                    this.snapshotsDisabled == other.snapshotsDisabled;
        }
        return false;
    }

    @Override
    public int hashCode() {
        return 37 * (37 * (37 * (17 + base.hashCode()) + Objects.hashCode(credentials)) + Boolean.hashCode(releasesDisabled)) + Boolean.hashCode(snapshotsDisabled);
    }

    @Override
    public String toString() {
        String credentialsString;
        if (credentials == null)
            credentialsString = "";
        else
            credentialsString = ", " + credentials;
        String releasesString = releasesDisabled ? ", releases = false" : "";
        String snapshotsString = snapshotsDisabled ? ", snapshots = false" : "";
        return "MavenRepository(" + base + credentialsString + releasesString + snapshotsString + ")";
    }


    public String getBase() {
        return base;
    }

    public Credentials getCredentials() {
        return credentials;
    }

    public MavenRepository withCredentials(Credentials credentials) {
        this.credentials = credentials;
        return this;
    }

    /** Whether this repository hosts releases, true by default */
    public boolean getReleases() {
        return !releasesDisabled;
    }

    public MavenRepository withReleases(boolean releases) {
        this.releasesDisabled = !releases;
        return this;
    }

    /** Whether this repository hosts snapshot versions, true by default */
    public boolean getSnapshots() {
        return !snapshotsDisabled;
    }

    public MavenRepository withSnapshots(boolean snapshots) {
        this.snapshotsDisabled = !snapshots;
        return this;
    }
}
