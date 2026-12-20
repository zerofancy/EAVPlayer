package android.net

/**
 * 单测专用：android.jar 桩里 Uri.parse 返回 null，而 DataSpec 要求非空 Uri；
 * Uri 的构造器是包私有的，故本类放在 android.net 包内。
 * EavDataSource 只读取 dataSpec.position，不关心 uri 语义。
 */
class FakeUri(private val path: String = "/test/test.eav") : Uri() {
    override fun isHierarchical(): Boolean = true
    override fun isRelative(): Boolean = false
    override fun getScheme(): String = "file"
    override fun getSchemeSpecificPart(): String = "//test/test.eav"
    override fun getEncodedSchemeSpecificPart(): String = "//test/test.eav"
    override fun getAuthority(): String = "test"
    override fun getEncodedAuthority(): String = "test"
    override fun getUserInfo(): String? = null
    override fun getEncodedUserInfo(): String? = null
    override fun getHost(): String = "test"
    override fun getPort(): Int = -1
    override fun getPath(): String = path
    override fun getEncodedPath(): String = path
    override fun getQuery(): String? = null
    override fun getEncodedQuery(): String? = null
    override fun getFragment(): String? = null
    override fun getEncodedFragment(): String? = null
    override fun getPathSegments(): List<String> = path.trim('/').split('/')
    override fun getLastPathSegment(): String = path.substringAfterLast('/')
    override fun toString(): String = "file:///test/test.eav"
    override fun buildUpon(): Uri.Builder = throw UnsupportedOperationException()
    override fun describeContents(): Int = 0
    override fun writeToParcel(dest: android.os.Parcel, flags: Int) = Unit
}
