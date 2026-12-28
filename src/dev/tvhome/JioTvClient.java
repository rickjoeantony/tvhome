package dev.tvhome;

/**
 * JioTV live channels: coming soon, so every call says so. To build (from the open-source
 * JioTV-Go project): sign-in with a Jio mobile number and an OTP texted to it (MOBILE_OTP), keeping
 * the access and refresh tokens in the OttSession and renewing them before they expire; the
 * channel list API mapped to IptvChannels (number, name, language or genre as the group, logo);
 * the live stream URL fetched at play time with the headers and cookies it wants, as HLS or as DASH
 * with a Widevine licence URL in the license_key form the player reads; and catch-up, which JioTV
 * offers for about a week: catchupDays, the per-day guide as Programmes, and the catch-up stream
 * for a programme's start and end.
 */
final class JioTvClient implements OttProvider {

    @Override
    public String type() {
        return IptvSource.JIOTV;
    }

    @Override
    public String brand() {
        return "JioTV";
    }

    @Override
    public SignIn signInMethod() {
        return SignIn.MOBILE_OTP;
    }

    @Override
    public boolean ready() {
        return false;
    }

    @Override
    public String about() {
        return "JioTV's live channels in TV Home, with a week of catch-up. Signing in will need a Jio mobile"
                + " number and the OTP Jio texts to it.";
    }
}
