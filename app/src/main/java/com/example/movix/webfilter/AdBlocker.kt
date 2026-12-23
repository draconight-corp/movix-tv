package com.example.movix.webfilter

import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/**
 * Bloqueur de pub/popup minimaliste pour les pages embed Movix.
 *
 * 1. Une liste de hosts à bloquer (régie pub + popunder connus). Une requête
 *    qui matche reçoit une réponse vide 200 (au lieu d'un network error qui
 *    pourrait casser des pages).
 * 2. Un bout de JS injecté dans chaque page qui désactive `window.open`,
 *    `window.alert/confirm/prompt`, neutralise les `<a target="_blank">`,
 *    intercepte les tentatives de redirection forcée via window.top.location,
 *    et masque les overlays plein-écran de clickjacking.
 */
object AdBlocker {

    /**
     * Liste de régies pub / trackers / popunders couramment chargés par les
     * sites de streaming embed. Pas exhaustif, mais couvre les plus gros.
     */
    private val BLOCKED_HOSTS: Set<String> = setOf(
        // Régies pub mainstream
        "googlesyndication.com", "doubleclick.net", "googletagservices.com",
        "googleadservices.com", "google-analytics.com", "googletagmanager.com",
        "adservice.google.com", "adsystem.amazon.com", "amazon-adsystem.com",
        "facebook.com", "facebook.net", "connect.facebook.net",
        "scorecardresearch.com", "quantserve.com", "adnxs.com", "rubiconproject.com",
        "pubmatic.com", "openx.net", "criteo.com", "criteo.net",
        "moatads.com", "adsrvr.org", "yandex.ru", "mc.yandex.ru",
        // Popunder + sketchy ad networks couramment vus sur les embeds
        "popads.net", "popcash.net", "popmyads.com", "propellerads.com",
        "propellerclick.com", "propu.sh", "adsterra.com", "adscpm.com",
        "exoclick.com", "exosrv.com", "trafficfactory.biz", "trafficjunky.net",
        "juicyads.com", "juicyads.rocks", "adcash.com", "ad-maven.com",
        "clickadu.com", "hilltopads.com", "revcontent.com", "outbrain.com",
        "taboola.com", "mgid.com", "redirectvoluum.com", "voluumtrk.com",
        "histats.com", "go2cloud.org", "go2top.xyz", "go2affise.com",
        "onclickads.net", "onclkds.com", "onclickperformance.com",
        "popcash.net", "popunder.net", "popmyads.com",
        "smartadserver.com", "trafficstars.com", "tsyndicate.com",
        "creativecdn.com", "smatoo.com", "media.net",
        "adskeeper.com", "adskeeper.co.uk", "adskeeper.net",
        // Pub-redirect typique vu sur uqload/vidmoly/voe et compagnie
        "linkscash.com", "yieldlove.com", "yllix.com", "highrevenuegate.com",
        "highperformancecpm.com", "topcreativeformat.com", "fastcontactmedia.com",
        // Ajouts : trackers VAST/VPAID, redirect chains, popunder modernes
        "aniview.com", "aniview.tv", "spotxchange.com", "spotx.tv",
        "adblade.com", "adsupply.com", "bidvertiser.com", "infolinks.com",
        "popunder.bid", "popunder.net", "trafmag.com", "adexc.net",
        "clickaine.com", "clickservices.org", "adventory.com",
        "adwizard.io", "syndication.exoclick.com", "syndication.adsrv.eacdn.com",
        "ads.exoclick.com", "main.exoclick.com", "static.exoclick.com",
        "outstream.exoclick.com", "syndication.outsmart.com",
        "trafficshop.com", "trafficforce.com", "advertica.com",
        "popunderclick.com", "ad-feeds.net", "advdelivery.com",
        "engagement-platform.com", "appsflyer.com",
        // Cryptominers + skimmers parfois greffés sur ces players
        "coinhive.com", "coin-hive.com", "jsecoin.com", "cryptoloot.pro",
        "minero.cc", "webmine.cz", "authedmine.com",
        // Notification spam / push subscription pushers
        "notifizr.com", "notif.io", "pushnative.com", "pushwhy.com",
        "pushedrich.com", "richpush.co", "pushmoney.com", "subscriptions.pushjs.com",
        // Toolbar/extension installers
        "ad.plus", "ad-delivery.net", "imasdk.googleapis.com",
        // Ad serving via TLD .top/.xyz souvent utilisés pour popunders
        "kerygmatickol.com", "spkywqo.com", "uwhsegcgn.com", "rixaba.com",
        "ushuasiaeve.com", "swatswenghe.com", "popsoma.com", "lijit.com"
    )

    /**
     * Patterns d'URL ad-server qui n'ont pas un host fixe (généralement des
     * paths typiques : /ads/, /adserver/, /pop/, /popup/, etc.).
     */
    private val BLOCKED_PATH_TOKENS: List<String> = listOf(
        "/ads/", "/adserver/", "/advert/", "/popunder", "/popup",
        "/ads.js", "/ad.js", "/adframe", "/banners/", "/adsbygoogle"
    )

    /**
     * Hôtes courants des players embed à ne JAMAIS bloquer même si une URL
     * leur ressemble (whitelist défensive).
     */
    private val ALLOWED_HOSTS: Set<String> = setOf(
        "uqload.cx", "uqload.is", "uqload.net", "uqload.io",
        "vidmoly.me", "vidmoly.net", "vidmoly.to",
        "voe.sx", "voe.sx", "doodstream.com", "doply.net",
        "filemoon.sx", "lulustream.com", "luluvdo.com",
        "wishonly.site", "darkibox.com", "veev.to", "waaw.to", "waaw1.tv",
        "listeamed.net", "mivalyo.com", "coflix.upn.one",
        "lecteurvideo.com", "lecteur3.xtremestream.xyz",
        "kakaflix.lol", "fsvid.lol", "vidzy.org", "ralphysuccessfull.org",
        "younetu.org", "lukefirst.lol", "minochinos.com", "hgcloud.to",
        "playmogo.com", "fembed.com", "upvid.co", "vidoza.net", "uptostream.link"
    )

    /**
     * Fragments de nom d'hôte de sites adultes / cam : bloqués quoi qu'il
     * arrive (requête, sous-frame ou navigation), même si un lecteur tente
     * d'y rediriger.
     */
    private val ADULT_HOST_TOKENS: List<String> = listOf(
        "porn", "xxx", "xvideos", "xnxx", "xhamster", "redtube", "youporn",
        "tube8", "spankbang", "eporner", "beeg", "motherless", "hentai",
        "chaturbate", "stripchat", "bongacams", "livejasmin", "camsoda",
        "cam4", "myfreecams", "onlyfans", "fansly", "brazzers", "adultfriend",
        "sexcam", "livesex", "sexchat", "dating", "milf", "nsfw", "erotic"
    )

    fun isAdultHost(host: String): Boolean {
        val h = host.lowercase()
        return ADULT_HOST_TOKENS.any { h.contains(it) }
    }

    /** "a.b.example.com" → "example.com" (suffisant pour comparer deux hôtes). */
    fun baseDomain(host: String): String {
        val parts = host.lowercase().trimEnd('.').split('.')
        return if (parts.size <= 2) parts.joinToString(".") else parts.takeLast(2).joinToString(".")
    }

    fun shouldBlock(url: String): Boolean {
        val parsed = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val host = parsed.host?.lowercase() ?: return false
        val path = parsed.path?.lowercase().orEmpty()

        if (isAdultHost(host)) return true

        // Whitelist gagne toujours (player officiel)
        if (ALLOWED_HOSTS.any { host == it || host.endsWith(".$it") }) return false

        // Blacklist suffix-match (sous-domaines inclus)
        if (BLOCKED_HOSTS.any { host == it || host.endsWith(".$it") }) return true

        // Path-based ad pattern (catch-all pour /ads/, /popunder etc.)
        if (BLOCKED_PATH_TOKENS.any { path.contains(it) }) return true

        return false
    }

    fun emptyResponse(): WebResourceResponse =
        WebResourceResponse(
            "text/plain",
            "utf-8",
            ByteArrayInputStream(ByteArray(0))
        )

    /**
     * Script injecté dans chaque page pour neutraliser popups et redirections
     * forcées. Exécuté avec evaluateJavascript après onPageStarted ET onPageFinished.
     */
    val ANTI_POPUP_JS = """
        (function() {
          try {
            // ── Popups / dialogs natifs ────────────────────────────────────
            // (filet JS uniquement : le vrai verrou est natif, cf.
            // WebPlaybackActivity — onCreateWindow refusé + navigation
            // principale verrouillée sur l'hôte du lecteur.)
            window.open = function() { return null; };
            window.alert = function() {};
            window.confirm = function() { return true; };
            window.prompt = function() { return null; };
            window.print = function() {};

            // ── Beforeunload / pagehide (forcent souvent un popup) ─────────
            window.onbeforeunload = null;
            window.onpagehide = null;
            try {
              var _add = EventTarget.prototype.addEventListener;
              EventTarget.prototype.addEventListener = function(type, listener, opts) {
                if (type === 'beforeunload' || type === 'pagehide' ||
                    type === 'unload' || type === 'visibilitychange') return;
                return _add.call(this, type, listener, opts);
              };
            } catch(e){}

            // ── Bloque redirection programmatique vers ad-server ───────────
            // Beaucoup d'embeds font: window.top.location = "url-pub" au 1er clic.
            // On wrappe document.location et window.top.location setter pour
            // ignorer toute URL qui ne matche pas l'origine de la page.
            try {
              var origin = location.origin;
              function isSafe(u) {
                if (!u) return true;
                try {
                  var parsed = new URL(u, location.href);
                  return parsed.origin === origin;
                } catch(e) { return true; }
              }
              try {
                var topProto = Object.getPrototypeOf(window.top) || Window.prototype;
                var locDesc = Object.getOwnPropertyDescriptor(topProto, 'location');
                if (!locDesc || locDesc.configurable !== false) {
                  Object.defineProperty(window.top, 'location', {
                    get: function() { return document.location; },
                    set: function(v) { if (isSafe(v)) document.location = v; }
                  });
                }
              } catch(e){}
              // Bloque les replace/assign sur location
              var _assign = location.assign.bind(location);
              var _replace = location.replace.bind(location);
              location.assign = function(u) { if (isSafe(u)) _assign(u); };
              location.replace = function(u) { if (isSafe(u)) _replace(u); };
            } catch(e){}

            // ── <a target="_blank"> et liens externes ──────────────────────
            document.addEventListener('click', function(e) {
              var a = e.target.closest && e.target.closest('a');
              if (a) {
                if (a.target === '_blank') a.target = '_self';
                // Si l'href quitte l'origine, on bloque le clic (l'embed peut
                // toujours utiliser des handlers JS internes pour son player)
                var href = a.getAttribute('href') || '';
                if (/^https?:\/\//i.test(href)) {
                  try {
                    var u = new URL(href, location.href);
                    if (u.origin !== location.origin) {
                      e.preventDefault(); e.stopPropagation();
                    }
                  } catch(e){}
                }
              }
            }, true);

            // ── Tueur de pop-ups pub blancs (VOE et autres players) ────────
            // VOE et certains players similaires affichent un gros carré
            // blanc opaque au-dessus de la vidéo qui ne disparaît qu'au clic.
            // On le détecte (background clair, taille importante, position
            // fixed/absolute, z-index élevé), on tente un clic sur les
            // boutons de fermeture connus, puis on synthétise un click sur
            // l'élément lui-même, puis on le retire.
            function isWhitishBg(s) {
              var bg = (s && s.backgroundColor) || '';
              // rgb(R,G,B) ou rgba(R,G,B,A) avec R,G,B >= 230 → blanc/quasi-blanc
              var m = bg.match(/rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)/);
              if (!m) return false;
              return parseInt(m[1],10) >= 230 &&
                     parseInt(m[2],10) >= 230 &&
                     parseInt(m[3],10) >= 230;
            }
            function tryClickClose(n) {
              var sels = [
                '.close', '.btn-close', '.modal-close', '.popup-close', '.ad-close',
                '[class*="close" i]', '[class*="dismiss" i]', '[class*="skip" i]',
                '[id*="close" i]', '[id*="dismiss" i]', '[id*="skip" i]',
                '[aria-label*="close" i]', '[aria-label*="fermer" i]',
                '[aria-label*="dismiss" i]', '[aria-label*="skip" i]',
                'button.close', 'button[title*="Close" i]', 'button[title*="Fermer" i]',
                'span.close', 'a.close'
              ];
              var clicked = false;
              for (var j = 0; j < sels.length; j++) {
                try {
                  var btns = n.querySelectorAll(sels[j]);
                  for (var k = 0; k < btns.length; k++) {
                    try { btns[k].click(); clicked = true; } catch(e){}
                  }
                } catch(e){}
              }
              return clicked;
            }
            function killWhitePopups() {
              try {
                var w = window.innerWidth, h = window.innerHeight;
                var nodes = document.querySelectorAll('div, section, aside, iframe');
                for (var i = 0; i < nodes.length; i++) {
                  var n = nodes[i];
                  try {
                    var s = window.getComputedStyle(n);
                    if (!s) continue;
                    if (s.position !== 'fixed' && s.position !== 'absolute') continue;
                    var r = n.getBoundingClientRect();
                    // Carré pub typique : > 25% de viewport sur les 2 axes
                    if (r.width < w * 0.25 || r.height < h * 0.25) continue;
                    if (parseInt(s.zIndex || '0', 10) < 10) continue;
                    if (!isWhitishBg(s)) continue;
                    // Sécurité : ne pas tuer le conteneur du player légitime
                    // (s'il contient un <video> ou un <iframe> de player connu).
                    if (n.querySelector && n.querySelector('video')) continue;
                    // Étape 1 : essayer un bouton de fermeture interne
                    var closed = tryClickClose(n);
                    // Étape 2 : synthétiser un click sur le popup (les
                    // redirections vers domaines externes sont déjà bloquées
                    // par les wrappers location/window.open au-dessus).
                    if (!closed) {
                      try {
                        var ev = new MouseEvent('click', {
                          bubbles: true, cancelable: true, view: window
                        });
                        n.dispatchEvent(ev);
                      } catch(e){}
                    }
                    // Étape 3 : retirer le noeud après une courte pause pour
                    // laisser le clic faire effet d'abord.
                    (function(el){
                      setTimeout(function(){ try { el.remove(); } catch(e){} }, 200);
                    })(n);
                  } catch(e){}
                }
              } catch(e){}
            }

            // ── Tueur d'overlays plein-écran de clickjacking ───────────────
            // Beaucoup d'embeds collent un <div> ou <iframe> transparent par
            // dessus le player qui redirige au 1er clic. On les détecte
            // périodiquement et on les retire.
            function killOverlays() {
              try {
                var w = window.innerWidth, h = window.innerHeight;
                var nodes = document.querySelectorAll('iframe, div, a');
                for (var i = 0; i < nodes.length; i++) {
                  var n = nodes[i];
                  var s = window.getComputedStyle(n);
                  if (!s) continue;
                  if (s.position !== 'fixed' && s.position !== 'absolute') continue;
                  var r = n.getBoundingClientRect();
                  // Cible : élément qui couvre > 60% de la viewport et est en haut z-index
                  if (r.width > w * 0.6 && r.height > h * 0.6 &&
                      parseInt(s.zIndex || '0', 10) > 100) {
                    // On laisse tranquille les iframes du player connu (host whitelist côté natif)
                    var tag = (n.tagName || '').toLowerCase();
                    if (tag === 'iframe') {
                      var src = (n.src || '').toLowerCase();
                      // Heuristique : si l'iframe ne contient pas "video"/"player"
                      // et est plein écran et translucide, c'est probablement un overlay pub.
                      var alpha = parseFloat(s.opacity || '1');
                      if (alpha < 0.5) { try { n.remove(); } catch(e){} continue; }
                      if (!/video|player|stream|embed/.test(src)) {
                        try { n.remove(); } catch(e){}
                      }
                    } else {
                      // div/a translucide ou vide = overlay
                      var hasText = (n.innerText || '').trim().length > 0;
                      var alpha2 = parseFloat(s.opacity || '1');
                      if (alpha2 < 0.5 || !hasText) {
                        // Certains lecteurs (turboembed / SeekStreaming) attendent
                        // un clic sur ce calque pour débloquer la lecture : on le
                        // simule. Rien ne s'ouvre : window.open est neutralisé
                        // ci-dessus. Pas sur un <a>, qui naviguerait.
                        if (tag === 'div' && !n.__movixClicked && !n.querySelector('video')) {
                          n.__movixClicked = true;
                          try { n.dispatchEvent(new MouseEvent('click', { cancelable: true })); } catch(e){}
                        }
                        try { n.remove(); } catch(e){}
                      }
                    }
                  }
                }
              } catch(e){}
            }
            function sweep() { killWhitePopups(); killOverlays(); }
            sweep();
            setTimeout(sweep, 800);
            setTimeout(sweep, 2000);
            setTimeout(sweep, 4000);
            setTimeout(sweep, 8000);
            // Boucle légère pour les pubs qui réapparaissent
            setInterval(killWhitePopups, 2500);
            try {
              new MutationObserver(function(){ sweep(); })
                .observe(document.documentElement, { childList: true, subtree: true });
            } catch(e){}
          } catch (e) {}
        })();
    """.trimIndent()

    /**
     * Tente de lancer la lecture sans intervention utilisateur :
     *  - démute et appelle .play() sur tous les <video> qui n'ont PAS encore démarré
     *  - clique tout bouton "play" évident (selectors les plus courants)
     *  - retry à 0/1.5s/3s/5s pour les players qui se chargent en JS
     *
     * IMPORTANT — respect de la pause utilisateur :
     * dès qu'une lecture a commencé (currentTime > 0), le script s'arrête
     * définitivement (flag __movixStarted). Ainsi, si l'utilisateur met en
     * pause juste après le démarrage, les retries différés (1,5 / 3 / 5 s) ne
     * viennent PLUS relancer la vidéo. tryPlay() ne touche d'ailleurs jamais
     * une <video> dont currentTime > 0.
     */
    val FORCE_PLAY_JS = """
        (function() {
          function anyStarted() {
            try {
              var vids = document.querySelectorAll('video');
              for (var i = 0; i < vids.length; i++) {
                var v = vids[i];
                // currentTime>0 = la lecture a déjà commencé (même si en pause).
                if (v.currentTime > 0 || (!v.paused && !v.ended && v.readyState > 2)) return true;
              }
            } catch(e){}
            return false;
          }
          function tryPlay() {
            // Une fois la lecture lancée, on ne combat plus jamais l'utilisateur.
            if (window.__movixStarted) return false;
            if (anyStarted()) { window.__movixStarted = true; return false; }
            var clicked = false;
            try {
              document.querySelectorAll('video').forEach(function(v){
                if (v.currentTime > 0) return; // ne pas relancer une vidéo en cours/pause
                try { v.muted = false; v.removeAttribute('muted'); v.play(); } catch(e){}
              });
            } catch(e){}
            var selectors = [
              '.vjs-big-play-button', '.jw-icon-display', '.jw-display-icon-display',
              '.plyr__control--overlaid', '.play-button', '.play_button', '.btn-play',
              'button.play', '.player-play', '.player_play', '.play-overlay',
              '#play', '#play-button', '#playButton',
              '[aria-label="Play"]', '[aria-label*="Play"]', '[aria-label*="Lire"]',
              '[title="Play"]', '[title*="Play"]',
              '.vjs-poster', '.video-overlay',
              '[class*="play-btn"]', '[class*="PlayBtn"]', '[class*="play_btn"]'
            ];
            for (var i = 0; i < selectors.length; i++) {
              try {
                document.querySelectorAll(selectors[i]).forEach(function(el){
                  if (el && el.offsetParent !== null) {
                    try { el.click(); clicked = true; } catch(e){}
                  }
                });
              } catch(e){}
            }
            return clicked;
          }
          tryPlay();
          setTimeout(tryPlay, 1500);
          setTimeout(tryPlay, 3000);
          setTimeout(tryPlay, 5000);
        })();
    """.trimIndent()

    /**
     * Suit la position de la vidéo principale et la remonte à l'app via
     * `MovixNative.onProgress`, puis, au premier lancement, replace la lecture
     * à la minute où on s'était arrêté (`MovixNative.resumeInfo`).
     *
     * Tant que la reprise n'est pas faite, rien n'est remonté : sinon les
     * premières secondes écraseraient la position enregistrée. Les vidéos de
     * moins de 2 min (pubs) sont ignorées.
     */
    val PROGRESS_JS = """
        (function() {
          if (window.__movixProgressInstalled || !window.MovixNative) return;
          window.__movixProgressInstalled = true;
          var session = -1, resumeAt = 0, tries = 0;
          try {
            var info = MovixNative.resumeInfo().split('|');
            session = parseInt(info[0], 10);
            resumeAt = parseInt(info[1], 10) || 0;
          } catch(e) { return; }
          // Le lecteur SeekStreaming (turboembed) a sa propre reprise, qui saute
          // avant que le flux soit prêt et reste bloquée en chargement : on
          // efface sa mémoire, c'est l'app qui replace la lecture.
          try {
            Object.keys(localStorage).forEach(function(k) {
              if (k.indexOf('resume:') === 0) localStorage.removeItem(k);
            });
          } catch(e) {}
          setInterval(function() {
            try {
              var v = null;
              document.querySelectorAll('video').forEach(function(x) {
                if (isFinite(x.duration) && x.duration > 120 && (!v || x.duration > v.duration)) v = x;
              });
              if (!v || !(v.currentTime > 0)) return;
              if (resumeAt !== 0) {
                var target = Math.max(resumeAt, 0);
                // Terminé si on y est (le lecteur a parfois sa propre reprise)
                if (Math.abs(v.currentTime - target) < 20 || target > v.duration - 10 || tries >= 5) {
                  resumeAt = 0;
                } else {
                  if (v.readyState >= 2 && !v.seeking) { tries++; v.currentTime = target; }
                  return;
                }
              }
              MovixNative.onProgress(session, v.currentTime, v.duration);
            } catch(e) {}
          }, 1000);
        })();
    """.trimIndent()

    /**
     * Détecte la VRAIE fin de lecture d'une <video> (événement `ended` ou
     * lecture arrivée à < 0,7 s de la fin) — à NE PAS confondre avec une pause.
     * Quand c'est détecté, appelle le pont natif `MovixNative.onVideoEnded()`
     * (une seule fois par page grâce au flag __movixEndedFired) pour que
     * l'activité enchaîne sur l'épisode suivant après un petit décompte.
     *
     * Ne fonctionne que pour les <video> du même document (players qui
     * n'enferment pas la vidéo dans une iframe cross-origin inaccessible).
     */
    val ENDED_DETECT_JS = """
        (function() {
          if (window.__movixEndedInstalled) return;
          window.__movixEndedInstalled = true;
          function fire() {
            if (window.__movixEndedFired) return;
            window.__movixEndedFired = true;
            try {
              if (window.MovixNative && window.MovixNative.onVideoEnded) {
                window.MovixNative.onVideoEnded();
              }
            } catch(e){}
          }
          function attach(v) {
            if (!v || v.__movixEndedAttached) return;
            v.__movixEndedAttached = true;
            try { v.addEventListener('ended', fire); } catch(e){}
          }
          function scan() {
            try { document.querySelectorAll('video').forEach(attach); } catch(e){}
          }
          scan();
          setInterval(scan, 2000);
          // Filet de sécurité : certains players ne lèvent pas 'ended'.
          // On considère "fini" si on est à < 0,7 s de la fin d'une vidéo
          // assez longue dont la lecture a réellement progressé.
          setInterval(function() {
            try {
              var vids = document.querySelectorAll('video');
              for (var i = 0; i < vids.length; i++) {
                var v = vids[i];
                if (v.ended) { fire(); return; }
                if (v.duration && isFinite(v.duration) && v.duration > 60 &&
                    v.currentTime > 5 && (v.duration - v.currentTime) < 0.7) {
                  fire(); return;
                }
              }
            } catch(e){}
          }, 1000);
          try {
            new MutationObserver(scan)
              .observe(document.documentElement, { childList: true, subtree: true });
          } catch(e){}
        })();
    """.trimIndent()
}
