package com.dorastream

/** What the WebView is currently showing. */
enum class PageState {
    /** Nothing usable yet, or the page did not answer. */
    LOADING,

    /** Cloudflare's check is running. */
    CHECKING,

    /** Cloudflare is asking the person to do something. */
    NEEDS_USER,

    /** Cloudflare refused this connection outright; there is nothing to tick. */
    BLOCKED,

    /** The real site. */
    SITE,
}

/**
 * Scripts run inside the WebView. They are plain ES5 because older Android TVs
 * ship a WebView that cannot parse anything newer.
 */
object CloudflarePageScripts {
    /**
     * Success means "the real site is on screen". Cookies are not consulted, since an expired
     * cf_clearance looks the same as a fresh one, and neither is the title alone, since it is
     * blank while a page starts loading.
     */
    val PROBE = """
        (function () {
          try {
            var d = document;
            if (!d.body || d.readyState === 'loading') return 'loading';
            var title = (d.title || '').toLowerCase();
            var challenge = typeof window._cf_chl_opt !== 'undefined' ||
              !!d.querySelector('#challenge-form, #challenge-running, #challenge-error-text') ||
              /just a moment|ddos-guard/.test(title);
            if (!challenge && d.querySelectorAll('a[href]').length >= 10) return 'site';
            var text = (d.body.innerText || '').slice(0, 3000).toLowerCase();
            if (/you have been blocked|error 10(06|07|08|09|15|20)|access denied/.test(text + title)) return 'blocked';
            if (!challenge) return 'loading';
            if (/completing the action below|verify you are human by/.test(text)) return 'user';
            return 'checking';
          } catch (e) { return 'loading'; }
        })()
    """.trimIndent()

    fun parseProbe(raw: String?): PageState = when (raw?.trim()?.trim('"')) {
        "site" -> PageState.SITE
        "user" -> PageState.NEEDS_USER
        "checking" -> PageState.CHECKING
        "blocked" -> PageState.BLOCKED
        else -> PageState.LOADING
    }

    /** Starts a request from inside the page. [url] and [form] must already be JS literals. */
    fun startRequest(id: Int, url: String, form: String?): String = """
        (function () {
          var all = window.__doraStream = window.__doraStream || {};
          var x = new XMLHttpRequest();
          var done = function (status) {
            all[$id] = {
              status: status,
              mitigated: status ? (x.getResponseHeader('cf-mitigated') || '') : '',
              body: status ? x.responseText : ''
            };
          };
          x.open(${if (form == null) "'GET'" else "'POST'"}, $url, true);
          ${if (form == null) "" else "x.setRequestHeader('Content-Type', 'application/x-www-form-urlencoded; charset=UTF-8');"}
          x.timeout = 30000;
          x.onload = function () { done(x.status); };
          x.onerror = x.ontimeout = x.onabort = function () { done(0); };
          x.send(${form ?: "null"});
        })()
    """.trimIndent()

    /** Returns the finished request as an object, or null while it is still running. */
    fun takeResult(id: Int): String = """
        (function () {
          var all = window.__doraStream;
          if (!all || !all[$id]) return null;
          var r = all[$id];
          delete all[$id];
          return r;
        })()
    """.trimIndent()
}
