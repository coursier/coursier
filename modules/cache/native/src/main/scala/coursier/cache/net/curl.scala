package coursier.cache.net

import scala.scalanative.unsafe._

/** Minimal libcurl bindings - enough for [[CurlEngine]].
  *
  * Everything here has been in libcurl since 7.68.0 (January 2020, for `curl_multi_wakeup`), and
  * the constants come from `curl/curl.h` and `curl/multi.h`, where they are part of the ABI. `long`
  * is `CLong`, which is 64 bits on the LP64 platforms libcurl is used on (Linux and macOS).
  */
@extern
@link("curl")
private[net] object curl {

  type CURL  = Ptr[Byte]
  type CURLM = Ptr[Byte]
  type Slist = Ptr[Byte]

  def curl_global_init(flags: CLong): CInt = extern

  def curl_easy_init(): CURL                                         = extern
  def curl_easy_cleanup(handle: CURL): Unit                          = extern
  def curl_easy_setopt(handle: CURL, option: CInt, args: Any*): CInt = extern
  def curl_easy_getinfo(handle: CURL, info: CInt, args: Any*): CInt  = extern
  def curl_easy_pause(handle: CURL, bitmask: CInt): CInt             = extern
  def curl_easy_strerror(code: CInt): CString                        = extern

  def curl_slist_append(list: Slist, string: CString): Slist = extern
  def curl_slist_free_all(list: Slist): Unit                 = extern

  def curl_multi_init(): CURLM                                              = extern
  def curl_multi_add_handle(multi: CURLM, handle: CURL): CInt               = extern
  def curl_multi_remove_handle(multi: CURLM, handle: CURL): CInt            = extern
  def curl_multi_perform(multi: CURLM, runningHandles: Ptr[CInt]): CInt     = extern
  def curl_multi_info_read(multi: CURLM, msgsInQueue: Ptr[CInt]): Ptr[Byte] = extern
  def curl_multi_wakeup(multi: CURLM): CInt                                 = extern
  def curl_multi_strerror(code: CInt): CString                              = extern
  @blocking
  def curl_multi_poll(
    multi: CURLM,
    extraFds: Ptr[Byte],
    extraNfds: CUnsignedInt,
    timeoutMs: CInt,
    numFds: Ptr[CInt]
  ): CInt = extern
}

private[net] object CurlConstants {

  final val CURL_GLOBAL_ALL = 3L

  // CURLoption, curl/curl.h
  private final val LONG          = 0
  private final val OBJECTPOINT   = 10000
  private final val FUNCTIONPOINT = 20000
  private final val OFF_T         = 30000

  final val CURLOPT_WRITEDATA                = OBJECTPOINT + 1
  final val CURLOPT_URL                      = OBJECTPOINT + 2
  final val CURLOPT_PROXY                    = OBJECTPOINT + 4
  final val CURLOPT_ERRORBUFFER              = OBJECTPOINT + 10
  final val CURLOPT_WRITEFUNCTION            = FUNCTIONPOINT + 11
  final val CURLOPT_HTTPHEADER               = OBJECTPOINT + 23
  final val CURLOPT_HEADERDATA               = OBJECTPOINT + 29
  final val CURLOPT_CUSTOMREQUEST            = OBJECTPOINT + 36
  final val CURLOPT_NOBODY                   = LONG + 44
  final val CURLOPT_FOLLOWLOCATION           = LONG + 52
  final val CURLOPT_CAINFO                   = OBJECTPOINT + 65
  final val CURLOPT_HEADERFUNCTION           = FUNCTIONPOINT + 79
  final val CURLOPT_HTTP_VERSION             = LONG + 84
  final val CURLOPT_NOSIGNAL                 = LONG + 99
  final val CURLOPT_PRIVATE                  = OBJECTPOINT + 103
  final val CURLOPT_CONNECTTIMEOUT_MS        = LONG + 156
  final val CURLOPT_POSTFIELDSIZE_LARGE      = OFF_T + 120
  final val CURLOPT_HTTP_TRANSFER_DECODING   = LONG + 157
  final val CURLOPT_HTTP_CONTENT_DECODING    = LONG + 158
  final val CURLOPT_COPYPOSTFIELDS           = OBJECTPOINT + 165
  final val CURLOPT_NOPROXY                  = OBJECTPOINT + 177
  final val CURLOPT_PROXYHEADER              = OBJECTPOINT + 228
  final val CURLOPT_HEADEROPT                = LONG + 229
  final val CURLOPT_SUPPRESS_CONNECT_HEADERS = LONG + 265

  final val CURL_HTTP_VERSION_1_1 = 2L
  final val CURLHEADER_SEPARATE   = 1L

  // CURLINFO, curl/curl.h
  private final val INFO_STRING = 0x100000
  private final val INFO_LONG   = 0x200000
  private final val INFO_OFF_T  = 0x600000

  final val CURLINFO_RESPONSE_CODE      = INFO_LONG + 2
  final val CURLINFO_PRIVATE            = INFO_STRING + 21
  final val CURLINFO_HTTP_CONNECTCODE   = INFO_LONG + 22
  final val CURLINFO_CONNECT_TIME_T     = INFO_OFF_T + 52
  final val CURLINFO_PRETRANSFER_TIME_T = INFO_OFF_T + 53

  final val CURL_WRITEFUNC_PAUSE = 0x10000001L
  final val CURLPAUSE_CONT       = 0
  final val CURL_ERROR_SIZE      = 256

  // CURLMSG, curl/multi.h
  final val CURLMSG_DONE = 1

  // CURLcode, curl/curl.h
  final val CURLE_OK                       = 0
  final val CURLE_COULDNT_RESOLVE_PROXY    = 5
  final val CURLE_COULDNT_RESOLVE_HOST     = 6
  final val CURLE_COULDNT_CONNECT          = 7
  final val CURLE_PARTIAL_FILE             = 18
  final val CURLE_OPERATION_TIMEDOUT       = 28
  final val CURLE_SSL_CONNECT_ERROR        = 35
  final val CURLE_ABORTED_BY_CALLBACK      = 42
  final val CURLE_GOT_NOTHING              = 52
  final val CURLE_SSL_ENGINE_NOTFOUND      = 53
  final val CURLE_SSL_ENGINE_SETFAILED     = 54
  final val CURLE_SEND_ERROR               = 55
  final val CURLE_RECV_ERROR               = 56
  final val CURLE_SSL_CERTPROBLEM          = 58
  final val CURLE_SSL_CIPHER               = 59
  final val CURLE_PEER_FAILED_VERIFICATION = 60
  final val CURLE_USE_SSL_FAILED           = 64
  final val CURLE_SSL_ENGINE_INITFAILED    = 66
  final val CURLE_SSL_CACERT_BADFILE       = 77
  final val CURLE_SSL_SHUTDOWN_FAILED      = 80
  final val CURLE_SSL_CRL_BADFILE          = 82
  final val CURLE_SSL_ISSUER_ERROR         = 83
  final val CURLE_SSL_PINNEDPUBKEYNOTMATCH = 90
  final val CURLE_SSL_INVALIDCERTSTATUS    = 91
  final val CURLE_PROXY                    = 97
  final val CURLE_SSL_CLIENTCERT           = 98

  val sslHandshakeErrors: Set[Int] = Set(
    CURLE_SSL_CONNECT_ERROR,
    CURLE_SSL_ENGINE_NOTFOUND,
    CURLE_SSL_ENGINE_SETFAILED,
    CURLE_SSL_CERTPROBLEM,
    CURLE_SSL_CIPHER,
    CURLE_PEER_FAILED_VERIFICATION,
    CURLE_USE_SSL_FAILED,
    CURLE_SSL_ENGINE_INITFAILED,
    CURLE_SSL_CACERT_BADFILE,
    CURLE_SSL_CRL_BADFILE,
    CURLE_SSL_ISSUER_ERROR,
    CURLE_SSL_PINNEDPUBKEYNOTMATCH,
    CURLE_SSL_INVALIDCERTSTATUS,
    CURLE_SSL_CLIENTCERT
  )
}
