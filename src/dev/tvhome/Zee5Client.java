package dev.tvhome;

/**
 * ZEE5 live channels: coming soon, so every call says so. To build (from JioTV-Go's ZEE5 work):
 * sign-in with a mobile number and OTP (MOBILE_OTP; ZEE5 also takes email and password), keeping
 * the access token in the OttSession; the live channel list mapped to IptvChannels; the stream URL
 * and its Widevine licence details fetched at play time in the license_key form the player reads.
 */
final class Zee5Client implements OttProvider {

    @Override
    public String type() {
        return IptvSource.ZEE5;
    }

    @Override
    public String brand() {
        return "ZEE5";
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
        return "ZEE5's live TV channels in TV Home. Signing in will need your ZEE5 mobile number and the OTP"
                + " it sends; most channels need a ZEE5 plan.";
    }
}
