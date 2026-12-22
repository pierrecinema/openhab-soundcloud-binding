package org.openhab.binding.soundcloud.internal.config;

import org.eclipse.jdt.annotation.NonNullByDefault;

@NonNullByDefault
public class SoundCloudConfiguration {
    public String clientId = "";
    public String clientSecret = "";
    public String redirectUri = "";
    /** Client ID of the SoundCloud web site. Empty: the binding reads it from soundcloud.com. */
    public String webClientId = "";
    /** Item that receives the stream URLs (router rule of old versions). Empty: send to the selected Chromecast. */
    public String playUriItem = "";
}
