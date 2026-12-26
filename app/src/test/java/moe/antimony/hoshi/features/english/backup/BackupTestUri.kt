package android.net

import android.os.Parcel

// The JVM Android stub has a package-private Uri constructor and no working Uri.parse.
// Only identity may cross the coordinator. Reading a document belongs to the injected actions.
internal object BackupTestUri : Uri() {
    override fun toString() = "content://test/backup"
    override fun buildUpon(): Builder = unsupported()
    override fun getAuthority(): String = unsupported()
    override fun getEncodedAuthority(): String = unsupported()
    override fun getEncodedFragment(): String = unsupported()
    override fun getEncodedPath(): String = unsupported()
    override fun getEncodedQuery(): String = unsupported()
    override fun getEncodedSchemeSpecificPart(): String = unsupported()
    override fun getEncodedUserInfo(): String = unsupported()
    override fun getFragment(): String = unsupported()
    override fun getHost(): String = unsupported()
    override fun getLastPathSegment(): String = unsupported()
    override fun getPath(): String = unsupported()
    override fun getPathSegments(): List<String> = unsupported()
    override fun getPort(): Int = unsupported()
    override fun getQuery(): String = unsupported()
    override fun getScheme(): String = unsupported()
    override fun getSchemeSpecificPart(): String = unsupported()
    override fun getUserInfo(): String = unsupported()
    override fun isHierarchical(): Boolean = unsupported()
    override fun isRelative(): Boolean = unsupported()
    override fun describeContents(): Int = unsupported()
    override fun writeToParcel(dest: Parcel, flags: Int): Unit = unsupported()

    private fun unsupported(): Nothing = error("Unexpected access to a picker URI")
}
