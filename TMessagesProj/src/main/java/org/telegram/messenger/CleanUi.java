package org.telegram.messenger;

/**
 * Central switches for the "light" UI build.
 *
 * <p>Keep the switches in one place so the removed surfaces are easy to audit and
 * can be toggled back for debugging.</p>
 */
public final class CleanUi {
    /** Hide Telegram Stories ("reels") everywhere in the UI and disable posting them. */
    public static final boolean HIDE_STORIES = true;
    /** Never request or render sponsored messages/ads inside chats. */
    public static final boolean HIDE_ADS = true;
    /** Hide promotional UI for Telegram Premium, Stars, gifts, TON/wallet and business. */
    public static final boolean HIDE_PAID_PROMO = true;
    /**
     * Open every external web link in the system browser instead of Telegram's built-in
     * browser (and instead of Chrome Custom Tabs). Internal links (t.me, tg://) are not
     * affected. The built-in browser code stays in the tree because Instant View,
     * web-auth and mini apps share parts of it.
     */
    public static final boolean FORCE_EXTERNAL_BROWSER = true;

    private CleanUi() {
    }
}
