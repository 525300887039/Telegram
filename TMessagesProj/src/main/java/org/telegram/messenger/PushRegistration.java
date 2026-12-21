package org.telegram.messenger;

/** One outstanding request per login and provider token. All transitions run on the main thread. */
final class PushRegistration {
    static final long REFRESH_MS = 3 * 60 * 60 * 1000L;
    private Attempt pending;
    private volatile long refreshAt;

    static final class Attempt {
        final long owner;
        final int loginTime;
        final long tokenVersion;

        Attempt(long owner, int loginTime, long tokenVersion) {
            this.owner = owner;
            this.loginTime = loginTime;
            this.tokenVersion = tokenVersion;
        }

        boolean matches(long owner, int loginTime, long tokenVersion) {
            return this.owner == owner && this.loginTime == loginTime && this.tokenVersion == tokenVersion;
        }
    }

    boolean due(long now) {
        long deadline = refreshAt;
        return deadline != 0 && now >= deadline;
    }

    Attempt begin(long owner, int loginTime, long version, boolean confirmed, long now) {
        if (owner == 0 || version == 0) return null;
        if (!due(now)) {
            if (pending != null && pending.matches(owner, loginTime, version)) return null;
            if (pending == null && confirmed) {
                if (refreshAt == 0) refreshAt = now + REFRESH_MS;
                return null;
            }
        }
        refreshAt = now + REFRESH_MS;
        return pending = new Attempt(owner, loginTime, version);
    }

    boolean finish(Attempt request) {
        if (request == null || pending != request) return false;
        pending = null;
        return true;
    }

    void reset() {
        pending = null;
        refreshAt = 0;
    }
}
