package dev.tvhome;

/**
 * JioHotstar live channels: coming soon, so every call says so. To build (from JioTV-Go's
 * JioHotstar work): sign-in with a mobile number and OTP (MOBILE_OTP), keeping the user token in the
 * OttSession and renewing it; the live channel list mapped to IptvChannels; the DASH or HLS stream
 * with its Widevine licence URL and headers fetched at play time in the license_key form the player
 * reads. The JioHotstar app itself stays installed for everything else.
 */
final class JioHotstarClient implements OttProvider {

    @Override
    public String type() {
        return IptvSource.JIOHOTSTAR;
    }

    @Override
    public String brand() {
        return "JioHotstar";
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
        return "JioHotstar's live TV channels in TV Home's channel browser. Signing in will need your mobile"
                + " number and the OTP it sends; the JioHotstar app keeps working as before.";
    }
}
