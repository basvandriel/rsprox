package net.rsprox.shared

import net.rsprox.cache.api.CacheProvider
import net.rsprox.shared.property.RootProperty

public interface SessionMonitor<T> {
    public fun onLogin(header: T)

    public fun onLogout(header: T)

    public fun onCacheUpdate(cacheProvider: CacheProvider)

    public fun onIncomingBytesPerSecondUpdate(bytesPerLastSecond: Long)

    public fun onOutgoingBytesPerSecondUpdate(bytesPerLastSecond: Long)

    public fun onNameUpdate(name: String)

    public fun onUserInformationUpdate(
        userId: Long,
        userHash: Long,
    )

    public fun onTranscribe(
        cycle: Int,
        property: RootProperty,
    )

    /**
     * Fired at every step of the client connection lifecycle before and during login.
     * Messages are prefixed with a tag in brackets, e.g. "[HTTP]", "[TCP]", "[LOGIN]", "[SERVER]".
     * The default implementation is a no-op so existing monitors do not need to override it.
     */
    public fun onConnectionEvent(message: String) {}
}
