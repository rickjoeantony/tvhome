package dev.tvhome;

/**
 * Tata Play live channels: coming soon, so every call says so. To build (from the user's own
 * Tata Play API notes): sign-in with the registered mobile number or subscriber ID and the Tata
 * Play password (ACCOUNT_PASSWORD), keeping the subscriber and session tokens in the OttSession;
 * the subscribed channel list mapped to IptvChannels; the DASH manifest fetched at play time with
 * its Widevine licence URL and headers (or a ClearKey licence where the service uses one) in the
 * license_key form the player reads; and catch-up: catchupDays, the per-day guide as Programmes,
 * and the catch-up stream for a programme.
 */
final class TataPlayClient implements OttProvider {

    @Override
    public String type() {
        return IptvSource.TATAPLAY;
    }

    @Override
    public String brand() {
        return "Tata Play";
    }

    @Override
    public SignIn signInMethod() {
        return SignIn.ACCOUNT_PASSWORD;
    }

    @Override
    public boolean ready() {
        return false;
    }

    @Override
    public String about() {
        return "The channels in your Tata Play pack, with catch-up. Signing in will need the mobile number"
                + " or subscriber ID registered with Tata Play and its password.";
    }
}
