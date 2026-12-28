package dev.tvhome;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

/**
 * A TV provider (SunNXT, JioTV, Tata Play...) as TV Home's channel browser, player and Settings see
 * it: how its account signs in, and its live channels, streams and guide as IptvChannels and
 * IptvStreams. IptvStore keeps the account as an IptvSource whose id is the provider's type, and
 * the sign-in state in an OttSession it saves. Settings, the browser's source picker, the config
 * receiver and the assistant read only the metadata here, so adding a provider is one class and a
 * line in OttProviders.
 *
 * Streams play through Android's own DRM: resolve() returns the manifest with a Widevine licence
 * URL and headers in inputstream.adaptive's license_key form, and the player asks the provider's
 * licence server with the TV's own CDM.
 *
 * Every call that may use the network runs on a worker thread. A provider that isn't built yet
 * keeps ready() false and the defaults below, which say it is coming soon.
 */
interface OttProvider {

    /** How the account signs in; Settings and tools/iptv-config.sh draw their pages from it. */
    enum SignIn {
        /** Mobile number, Send OTP, then the code. */
        MOBILE_OTP,
        EMAIL_PASSWORD,
        MOBILE_PASSWORD,
        /** Mobile number or email, and a password. */
        ACCOUNT_PASSWORD,
        /** A token copied from the provider's website or app. */
        TOKEN_PASTE
    }

    /** IptvSource.type and the source's id, e.g. IptvSource.SUNNXT. */
    String type();

    String brand();

    SignIn signInMethod();

    /** False until the client works: shown greyed as coming soon. */
    boolean ready();

    /** For the provider's Settings page: what it plays, and what signing in needs. */
    String about();

    /** The account field's label, or null when there is none (a pasted token). */
    default String accountLabel() {
        switch (signInMethod()) {
            case MOBILE_OTP:
            case MOBILE_PASSWORD:
                return "Mobile number";
            case EMAIL_PASSWORD:
                return "Email";
            case ACCOUNT_PASSWORD:
                return "Mobile number or email";
            default:
                return null;
        }
    }

    default String secretLabel() {
        switch (signInMethod()) {
            case MOBILE_OTP:
                return "OTP";
            case TOKEN_PASTE:
                return "Token";
            default:
                return "Password";
        }
    }

    /** Channel languages the user can pick, lower case, in the provider's order; empty for none. */
    default List<String> languages() {
        return Collections.emptyList();
    }

    default IOException comingSoon() {
        return new IOException(brand() + " support is coming soon");
    }

    /** MOBILE_OTP: asks the provider to text a code to source.username. */
    default void sendOtp(IptvSource source, OttSession session) throws IOException {
        throw comingSoon();
    }

    /**
     * Signs in with secret: the password (password methods), the code (MOBILE_OTP) or the token
     * (TOKEN_PASTE). Throws with a message the user can act on when the provider refuses.
     */
    default void signIn(IptvSource source, OttSession session, String secret) throws IOException {
        throw comingSoon();
    }

    /** Tells the provider this TV signs out, when it has a way; IptvStore forgets the session after. */
    default void signOut(IptvSource source, OttSession session) throws IOException {
    }

    default boolean signedIn(IptvSource source, OttSession session) {
        return false;
    }

    /** Live channels, signing in again first when the session needs it. */
    default List<IptvChannel> channels(IptvSource source, OttSession session) throws IOException {
        throw comingSoon();
    }

    /** What to play now: manifest URL, headers and DRM props. */
    default IptvStream resolve(IptvSource source, OttSession session, IptvChannel channel) throws IOException {
        throw comingSoon();
    }

    /** Days of catch-up the channel offers; 0 when none. */
    default int catchupDays(IptvSource source, IptvChannel channel) {
        return 0;
    }

    /** The guide for the local day starting at dayStart, oldest first; empty when there is none. */
    default List<Programme> programmes(IptvSource source, OttSession session, IptvChannel channel, long dayStart)
            throws IOException {
        return Collections.emptyList();
    }

    /** A catch-up stream from start to end (milliseconds). */
    default IptvStream resolve(IptvSource source, OttSession session, IptvChannel channel, long start, long end)
            throws IOException {
        throw new IOException(brand() + " has no catch-up");
    }

    /** Extra words for the status line ("plan ends 3 Jan"); "" for none. */
    default String note(IptvSource source, OttSession session) {
        return "";
    }
}
