package com.ozgurluk.kilidi

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.telecom.TelecomManager
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Toast

/**
 * Kilit penceresi içindeyken ya da "Bağımlılar İçin" modunda günlük sınır dolduğunda, izin
 * verilmeyen bir uygulamanın penceresi açılırsa kullanıcıyı [MainActivity] (grid ekranı) üzerine
 * geri gönderir. "Bağımlılar İçin" modunda serbest olmayan uygulamalarda geçen süreyi de sayar.
 *
 * Tüm ayarlar [LockSettings] üzerinden (kalıcı) okunur; süreç öldürülse ya da telefon yeniden
 * başlasa bile kilit ayarları kaybolmaz.
 */
class AppBlockerService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private var lastBounceAt = 0L
    private var lastSettingsToastAt = 0L

    /** Ekranda en son öne gelen "gerçek" uygulama (klavye, bildirim paneli vb. hariç). */
    private var foregroundPkg: String? = null

    /** Paket yükleyicide hangi ekranın açık olduğu (kurulum serbest, kaldırma engelli). */
    private var foregroundClass: String? = null

    /** Kullanım sayacı: son ölçüm anı ve henüz kaydedilmemiş milisaniyeler. */
    private var lastMeasureAt = 0L
    private var pendingUsageMs = 0L
    private var warnedDate: String? = null
    private var launcherPkgs: Set<String> = emptySet()

    /**
     * Fotoğraf seçici, galeri ve kamera uygulamaları. Serbest bir uygulamanın içinden (ör.
     * WhatsApp'ta fotoğraf eklerken) açıldıklarında o uygulamanın parçası sayılırlar.
     */
    private var mediaPkgs: Set<String> = emptySet()

    /** Şu an açık olan galeri/kamera hangi serbest uygulamadan açıldı (yoksa null). */
    private var borrowHost: String? = null

    /** "paket/sınıf" → bu pencere gerçek bir uygulama ekranı (Activity) mı? */
    private val activityCache = HashMap<String, Boolean>()

    /** Telefon süresi yedeği (kullanım erişimi yoksa) ve widget yenileme zamanlaması. */
    private var pendingScreenMs = 0L
    private val pendingLinkedMs = HashMap<String, Long>()
    private var lastWidgetUpdateAt = 0L

    /** Ayarlar ekranı taramasının sıklık sınırı. */
    private var lastSettingsScanAt = 0L

    /** Yüzen pencere / PiP kalkanı ve tarama sıklık sınırı. */
    private var floatingGuard: FloatingGuard? = null
    private var lastFloatingScanAt = 0L

    /**
     * Pencere olayları yalnızca uygulama değişince gelir. Kilit saati başladığında yasaklı bir
     * uygulama zaten açıksa hiçbir olay gelmez; bu denetleyici o durumu da yakalar.
     */
    private val watchdog = object : Runnable {
        override fun run() {
            // Bir adımda hata çıksa bile denetleyici asla durmamalı; eskiden tek bir hata
            // döngüyü kalıcı olarak öldürüyor ve sınır/mola bitince kilit devreye girmiyordu.
            lastBeat = SystemClock.elapsedRealtime()
            try {
                AddictGuard.expireIfDone(this@AppBlockerService)
                // Mola sırasında da sayaç sıcak kalsın; mola bitince karar eski değerle verilmesin.
                if (LockSettings.isAddictModeOn(this@AppBlockerService)) {
                    LockSettings.usageSecondsToday(this@AppBlockerService)
                }
                measureUsage()
                refreshWidgetIfDue()
                updateFloating(force = true)
                reconcileForeground()
                foregroundPkg?.let { pkg ->
                    if (pkg in SETTINGS_PACKAGES && isUserLooking()) guardSettings(force = true)
                    if (isUserLooking() && shouldBlock(pkg)) {
                        Log.d(TAG, "Engellendi (zaten açıktı): $pkg")
                        bringLockScreenToFront()
                    }
                }
                if (++guardCheckCounter % 15 == 0) GuardService.ensureRunning(this@AppBlockerService)
            } catch (e: Exception) {
                Log.w(TAG, "Denetleyicide hata", e)
            } finally {
                handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
            }
        }
    }

    private var guardCheckCounter = 0

    override fun onServiceConnected() {
        connected = true
        lastBeat = SystemClock.elapsedRealtime()
        LockSettings.addMetrolistOnce(this)
        super.onServiceConnected()
        launcherPkgs = queryLauncherPackages()
        mediaPkgs = queryMediaPackages()
        floatingGuard = FloatingGuard(this)
        lastMeasureAt = SystemClock.elapsedRealtime()
        if (LockSettings.isAddictModeOn(this)) AddictGuard.harden(this)
        handler.removeCallbacks(watchdog)
        handler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
        GuardService.ensureRunning(this)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        connected = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        flushUsage(force = true)
        floatingGuard?.clear()
        floatingGuard = null
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        // Yüzen pencere / PiP açıldı, taşındı ya da kapandı
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            updateFloating(force = false)
            return
        }
        val pkg = event.packageName?.toString() ?: return

        // Ayarlar içindeki gezinti (alt sayfalar) çoğu zaman yalnızca içerik değişimi olarak gelir.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (pkg in SETTINGS_PACKAGES && pkg == foregroundPkg) guardSettings(force = false)
            return
        }
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val className = event.className?.toString()

        // Klavye, izin diyalogları, bildirim paneli gibi pencereler altta açık olan uygulamanın
        // "parçası" sayılır: ne engellenir ne de ön plandaki uygulama bilgisini değiştirir.
        if (isHelperWindow(pkg, className)) {
            // Geri / son uygulamalar tuşuyla açık bir uygulamaya dönülünce olay bazen Activity
            // olmayan bir sınıf adıyla gelir. Ekranda gerçekten hangi uygulamanın olduğuna bak.
            if (reconcileForeground() && isUserLooking()) {
                foregroundPkg?.let { if (shouldBlock(it)) bringLockScreenToFront() }
            }
            return
        }

        // Uygulama değişmeden önce o ana kadarki süreyi eski uygulamaya yaz.
        measureUsage()
        updateBorrow(previous = foregroundPkg, pkg = pkg)
        foregroundPkg = pkg
        foregroundClass = className
        if (pkg in SETTINGS_PACKAGES) {
            guardSettings(force = true)
            return
        }
        if (shouldBlock(pkg)) {
            Log.d(TAG, "Engellendi: $pkg ($className)")
            if (pkg in INSTALLER_PACKAGES && !LockSettings.shouldLockNow(this)) {
                Toast.makeText(this, "Koruma sürerken uygulama kaldırılamaz.", Toast.LENGTH_SHORT).show()
            }
            bringLockScreenToFront()
        }
    }

    private fun shouldBlock(pkg: String): Boolean {
        if (pkg == packageName) return false // kendi ekranımız
        // Ayarlar her zaman açılabilir; içindeki tehlikeli ekranları guardSettings() engeller.
        if (pkg in SETTINGS_PACKAGES) return false
        // Paket yükleyici: güncelleme ve kurulum her zaman serbest (uygulamanın yeni sürümü
        // kurulabilsin); koruma sürerken (takvimli gün ya da Bağımlılar İçin) yalnızca kaldırma
        // ekranı açılamaz.
        if (pkg in INSTALLER_PACKAGES) {
            return LockSettings.isTamperProtected(this) && isUninstallScreen(foregroundClass)
        }
        if (!LockSettings.shouldLockNow(this)) return false
        if (LinkedApps.isLinked(pkg)) return false // Anki ve Perde her zaman serbest
        if (isBorrowed(pkg)) return false // serbest uygulamanın açtığı galeri/kamera
        return pkg !in LockSettings.allowedApps(this) // seçilen serbest uygulamalar
    }

    // ---- Serbest uygulamanın açtığı galeri / kamera -------------------------------------------

    /**
     * WhatsApp gibi serbest bir uygulama fotoğraf eklemek için galeriyi, fotoğraf seçiciyi ya da
     * kamerayı açarsa bu ekranlar o uygulamanın parçası sayılır. Galeri ana ekrandan doğrudan
     * açılırsa yine kilitlidir; galeriden başka bir uygulamaya geçilince izin biter.
     */
    private fun updateBorrow(previous: String?, pkg: String) {
        borrowHost = when {
            pkg !in mediaPkgs -> null
            borrowHost != null -> borrowHost // galeri → kamera → galeri zinciri
            previous != null && previous != pkg && isFreeHost(previous) -> previous
            else -> null
        }
    }

    private fun isFreeHost(pkg: String): Boolean =
        pkg in LockSettings.allowedApps(this) || LinkedApps.isLinked(pkg)

    private fun isBorrowed(pkg: String): Boolean = borrowHost != null && pkg in mediaPkgs

    /** Fotoğraf seçen / çeken / gösteren uygulamalar (tarayıcılar ve sosyal medya hariç). */
    private fun queryMediaPackages(): Set<String> {
        val intents = mutableListOf(
            Intent(Intent.ACTION_PICK).setType("image/*"),
            Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE),
            Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse("content://media/external/images/media/1"), "image/*"),
            Intent(Intent.ACTION_EDIT).setDataAndType(Uri.parse("content://media/external/images/media/1"), "image/*"),
            Intent(MediaStore.ACTION_IMAGE_CAPTURE),
            Intent(MediaStore.ACTION_VIDEO_CAPTURE)
        )
        if (Build.VERSION.SDK_INT >= 33) intents += Intent(MediaStore.ACTION_PICK_IMAGES)
        val found = HashSet<String>(KNOWN_MEDIA_PACKAGES)
        for (intent in intents) found += resolvePackages(intent)
        val browsers = resolvePackages(
            Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).addCategory(Intent.CATEGORY_BROWSABLE)
        )
        return found.filter {
            it != packageName && it !in launcherPkgs && it !in browsers && LockSettings.isWhitelistable(it)
        }.toSet()
    }

    @Suppress("DEPRECATION")
    private fun resolvePackages(intent: Intent): Set<String> = try {
        packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            .map { it.activityInfo.packageName }
            .toSet()
    } catch (e: Exception) {
        emptySet()
    }

    /**
     * Pencere gerçek bir uygulama ekranı (Activity) mı? Ses paneli, bildirimler, açılır
     * menüler, diyaloglar gibi pencereler Activity değildir; bunlar ön plandaki uygulamayı
     * değiştirmez ve kilit ekranına atmaz.
     */
    /**
     * Ekranda gerçekten öndeki uygulama penceresinin paketi (pencere listesinden). Olaylar
     * kaçırılsa ya da yanlış sınıf adıyla gelse bile kilidin atlatılmasını engeller.
     */
    private fun topAppPackage(): String? = try {
        val apps = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
        val top = apps.firstOrNull { it.isActive } ?: apps.firstOrNull { it.isFocused }
            ?: apps.firstOrNull()
        top?.root?.packageName?.toString()
    } catch (e: Exception) {
        null
    }

    /**
     * Öndeki uygulama bilgisini ekrandaki gerçek pencereyle eşitler. Klavye ve arama ekranı
     * öndeki uygulamayı değiştirmez. Değişiklik olduysa true döner.
     */
    private fun reconcileForeground(): Boolean {
        val real = topAppPackage() ?: return false
        if (real == foregroundPkg) return false
        if (real in inputMethodPackages() || real == defaultDialerPackage()) return false
        if (real in ALWAYS_ALLOWED) return false
        // Fotoğraf düzenleyici, paylaşım menüsü, fotoğraf seçici gibi ikonu olmayan ekranlar
        // altta açık olan uygulamanın parçasıdır (eskiden 2 sn sonra bu satırda kilide atılıyordu).
        if (isPartOfCurrentApp(real)) return false
        measureUsage()
        updateBorrow(previous = foregroundPkg, pkg = real)
        foregroundPkg = real
        foregroundClass = null
        if (real in SETTINGS_PACKAGES) guardSettings(force = true)
        return true
    }

    private fun isActivityWindow(pkg: String, className: String?): Boolean {
        if (className.isNullOrEmpty()) return true // bilinmiyor: eski davranış
        val key = "$pkg/$className"
        activityCache[key]?.let { return it }
        val result = try {
            packageManager.getActivityInfo(ComponentName(pkg, className), 0)
            true
        } catch (e: PackageManager.NameNotFoundException) {
            false
        } catch (e: Exception) {
            true
        }
        if (activityCache.size > 500) activityCache.clear()
        activityCache[key] = result
        return result
    }

    /**
     * Kilit sürerken serbest olmayan uygulamaların yüzen pencerelerini ve PiP videolarını kapatır.
     * Pencere olayları çok sık gelebildiği için en fazla 250 ms'de bir tarar; watchdog her iki
     * saniyede bir son durumu yeniden uygular.
     */
    private fun updateFloating(force: Boolean) {
        val guard = floatingGuard ?: return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastFloatingScanAt < FLOATING_SCAN_MIN_MS) {
            handler.removeCallbacks(floatingRetry)
            handler.postDelayed(floatingRetry, FLOATING_SCAN_MIN_MS)
            return
        }
        lastFloatingScanAt = now
        val locked = LockSettings.shouldLockNow(this) && isUserLooking()
        guard.update(locked, if (locked) LockSettings.limitExcludedPackages(this) else emptySet())
    }

    private val floatingRetry = Runnable { updateFloating(force = true) }

    private fun isUninstallScreen(className: String?): Boolean =
        className?.contains("uninstall", ignoreCase = true) == true

    // ---- Ayarlar: yalnızca kilidi kapatmaya yarayan ekranlar engellenir ----------------------

    /**
     * Ayarlar açıkken ekrandaki yazılara bakar. Koruma sürüyorsa ve ekran bu uygulamanın
     * Erişilebilirlik / uygulama bilgisi / izin sayfası, cihaz yöneticisi, tarih-saat, fabrika
     * ayarlarına sıfırlama ya da USB hata ayıklama ekranıysa bir önceki sayfaya geri döner.
     */
    private fun guardSettings(force: Boolean) {
        if (!LockSettings.isTamperProtected(this)) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastSettingsScanAt < SETTINGS_SCAN_MIN_MS) return
        lastSettingsScanAt = now

        val root = try { rootInActiveWindow } catch (e: Exception) { null } ?: return
        if (root.packageName?.toString() !in SETTINGS_PACKAGES) return
        val text = StringBuilder()
        collectText(root, text, intArrayOf(0))
        val screen = normalize(text.toString())
        val reason = dangerReason(screen) ?: return

        Log.d(TAG, "Ayarlar ekranı engellendi: $reason")
        performGlobalAction(GLOBAL_ACTION_BACK)
        if (now - lastSettingsToastAt > 1500L) {
            lastSettingsToastAt = now
            Toast.makeText(this, "Koruma sürerken bu ayar açılamaz ($reason).", Toast.LENGTH_SHORT).show()
        }
    }

    private fun collectText(node: AccessibilityNodeInfo?, out: StringBuilder, count: IntArray) {
        if (node == null || count[0] > MAX_SCAN_NODES) return
        count[0]++
        node.text?.let { out.append(it).append('\n') }
        node.contentDescription?.let { out.append(it).append('\n') }
        for (i in 0 until node.childCount) collectText(node.getChild(i), out, count)
    }

    private fun dangerReason(screen: String): String? {
        // Uygulamanın "Arka planda çalışma izinleri" düğmesiyle açılan otomatik başlatma / pil
        // ekranları kısa bir süre açık kalabilir; bu sürede de durdurma, kaldırma, erişilebilirlik
        // ve cihaz yöneticisi ekranları kapalı kalır.
        if (LockSettings.isSetupWindowOpen() &&
            SETUP_WORDS.any { screen.contains(it) } &&
            SETUP_FORBIDDEN_WORDS.none { screen.contains(it) }
        ) return null
        val myLabel = normalize(applicationInfo.loadLabel(packageManager).toString())
        val mentionsMe = screen.contains(myLabel) || screen.contains("bagimlilar icin") ||
            screen.contains(normalize("Bağımlılar İçin"))
        if (mentionsMe) {
            // Kullanım erişimi henüz verilmediyse o sayfa açık kalsın (telefon süresi için).
            val usagePage = USAGE_ACCESS_WORDS.any { screen.contains(it) }
            if (usagePage && !ActivityStore.hasUsageAccess(this)) return null
            if (DEVICE_ADMIN_WORDS.any { screen.contains(it) }) return "cihaz yöneticisi"
            if (APP_PAGE_WORDS.any { screen.contains(it) }) return "uygulama ayarları"
        }
        if (DATE_TIME_WORDS.any { screen.contains(it) }) return "tarih ve saat"
        if (RESET_WORDS.any { screen.contains(it) }) return "sıfırlama"
        if (DEBUG_WORDS.any { screen.contains(it) }) return "geliştirici seçenekleri"
        return null
    }

    // ---- Etkinlik paneli: widget ve telefon süresi yedeği --------------------------------------

    private fun refreshWidgetIfDue() {
        val now = SystemClock.elapsedRealtime()
        if (!isUserLooking() || now - lastWidgetUpdateAt < WIDGET_REFRESH_MS) return
        lastWidgetUpdateAt = now
        try {
            ActivityWidget.updateAll(this)
        } catch (e: Exception) {
            Log.w(TAG, "Widget güncellenemedi", e)
        }
    }

    // ---- Bağımlılar İçin: kullanım sayacı -------------------------------------------------------

    /** Son ölçümden bu yana geçen süreyi, sayılması gerekiyorsa sayaca ekler. */
    private fun measureUsage() {
        val now = SystemClock.elapsedRealtime()
        // Telefon uykudayken watchdog çalışmaz; aradaki uzun boşluk kullanım sayılmasın.
        val delta = (now - lastMeasureAt).coerceIn(0L, MAX_MEASURE_GAP_MS)
        lastMeasureAt = now
        val pkg = foregroundPkg
        val looking = isUserLooking()
        if (pkg != null && looking && countsTowardLimit(pkg)) {
            pendingUsageMs += delta
        }
        val linkedCategory = pkg?.let { LinkedApps.categoryFor(it) }
        if (looking && pkg != null && linkedCategory != null) {
            // Anki / Perde: telefon süresine değil ders / gitar çubuğuna yazılır.
            pendingLinkedMs[linkedCategory] = (pendingLinkedMs[linkedCategory] ?: 0L) + delta
        } else if (looking && pkg != null && pkg !in launcherPkgs) {
            pendingScreenMs += delta
        }
        if (pendingScreenMs >= FLUSH_EVERY_MS) {
            val s = pendingScreenMs / 1000L
            pendingScreenMs -= s * 1000L
            ActivityStore.addFallbackScreenSeconds(this, s)
        }
        pendingLinkedMs.entries.forEach { e ->
            if (e.value >= FLUSH_EVERY_MS) {
                val s = e.value / 1000L
                e.setValue(e.value - s * 1000L)
                ActivityStore.addFallbackLinkedSeconds(this, e.key, s)
            }
        }
        flushUsage(force = false)
    }

    private fun flushUsage(force: Boolean) {
        if (pendingUsageMs < 1000L) return
        if (!force && pendingUsageMs < FLUSH_EVERY_MS &&
            LockSettings.remainingUsageSeconds(this) * 1000L > pendingUsageMs + FLUSH_EVERY_MS
        ) return
        val seconds = pendingUsageMs / 1000L
        pendingUsageMs -= seconds * 1000L
        LockSettings.addUsageSeconds(this, seconds)
        maybeWarn()
    }

    /** Sınıra 10 dakika kala bir kez uyarır. */
    private fun maybeWarn() {
        val today = java.time.LocalDate.now().toString()
        if (warnedDate == today) return
        val remaining = LockSettings.remainingUsageSeconds(this)
        if (remaining in 1..WARN_BEFORE_SECONDS) {
            warnedDate = today
            Toast.makeText(
                this,
                "Bugünkü 2 saatten ${(remaining + 59) / 60} dakika kaldı.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /** Bu uygulamada geçen süre günlük sınırdan düşer mi? */
    private fun countsTowardLimit(pkg: String): Boolean {
        if (!LockSettings.isAddictModeOn(this)) return false
        if (LockSettings.isInBreak(this)) return false // mola saatleri sayılmaz
        if (pkg == packageName) return false
        if (LinkedApps.isLinked(pkg)) return false // Anki → ders, Perde → gitar süresi
        if (isBorrowed(pkg)) return false // WhatsApp'ta fotoğraf seçmek sınıra sayılmaz
        if (pkg in ALWAYS_ALLOWED || pkg in SETTINGS_PACKAGES || pkg in INSTALLER_PACKAGES) return false
        if (pkg in launcherPkgs) return false // ana ekran
        if (isPartOfCurrentApp(pkg)) return false
        if (pkg in inputMethodPackages() || pkg == defaultDialerPackage()) return false
        return pkg !in LockSettings.allowedApps(this)
    }

    @Suppress("DEPRECATION")
    private fun queryLauncherPackages(): Set<String> = try {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            .map { it.activityInfo.packageName }
            .toSet()
    } catch (e: Exception) {
        emptySet()
    }

    /** Ekran kapalıyken ya da telefon kilitliyken kilit ekranını açmaya çalışma. */
    private fun isUserLooking(): Boolean {
        val interactive = getSystemService(PowerManager::class.java)?.isInteractive ?: true
        val keyguardLocked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked ?: false
        return interactive && !keyguardLocked
    }

    /**
     * Serbest bir uygulamanın "parçası" sayılan pencereler. Bunlar yüzünden kilit ekranına
     * geri atılmamalı; aksi halde örneğin WhatsApp'ta klavye açılınca grid ekranı geri gelir.
     */
    private fun isHelperWindow(pkg: String, className: String?): Boolean {
        if (pkg in ALWAYS_ALLOWED) return true
        // Ayarlar ve paket yükleyici her zaman denetlenir (kaldırma ekranı vb.).
        if (pkg in SETTINGS_PACKAGES || pkg in INSTALLER_PACKAGES) return false
        // Galeriden "Düzenle" (HyperOS: com.miui.mediaeditor), paylaşım menüsü, Android 15 fotoğraf
        // seçicisi gibi ana ekranda ikonu olmayan ekranlar o an kullanılan uygulamanın parçasıdır.
        if (isPartOfCurrentApp(pkg)) return true
        // Ses paneli, açılır menü, diyalog gibi Activity olmayan pencereler (HyperOS'ta ses
        // tuşuna basınca açılan panel dahil) ön plandaki uygulamayı değiştirmez.
        if (!isActivityWindow(pkg, className)) return true
        // Klavye (IME) penceresi: sınıf adı ya da yüklü klavye paketlerinden biri
        if (className != null && className.startsWith("android.inputmethodservice.")) return true
        if (pkg in inputMethodPackages()) return true
        // Gelen/giden arama ekranı
        return pkg == defaultDialerPackage()
    }

    /**
     * İkonu olmayan (kendi başına açılamayan) bir paket mi? Ana ekran uygulamaları hariç: bazı
     * launcher'ların uygulama çekmecesi ikonu yoktur ama kilit sırasında yine yasak olmalıdır.
     */
    private fun isPartOfCurrentApp(pkg: String): Boolean =
        pkg != packageName && pkg !in launcherPkgs && !SystemUsage.isLaunchable(this, pkg)

    private fun inputMethodPackages(): Set<String> = try {
        getSystemService(InputMethodManager::class.java)
            ?.enabledInputMethodList
            ?.map { it.packageName }
            ?.toSet()
            ?: emptySet()
    } catch (e: Exception) {
        emptySet()
    }

    private fun defaultDialerPackage(): String? = try {
        getSystemService(TelecomManager::class.java)?.defaultDialerPackage
    } catch (e: Exception) {
        null
    }

    private fun bringLockScreenToFront() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastBounceAt < BOUNCE_DEBOUNCE_MS) return
        lastBounceAt = now

        // Not: Burada "ana ekrana dön" (GLOBAL_ACTION_HOME) KULLANILMAZ. Kilit sürerken ana ekran
        // da yasak sayıldığı için sonsuz döngüye girer; ayrıca Android ana ekran hareketinden
        // sonra arka plandan etkinlik açmayı birkaç saniye geciktirir ve kilit ekranı açılamaz.

        val lockIntent = Intent(this, MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        )
        try {
            startActivity(lockIntent)
        } catch (e: Exception) {
            Log.w(TAG, "Kilit ekranı açılamadı", e)
        }
    }

    override fun onInterrupt() {}

    companion object {
        const val TAG = "OzgurlukKilidi"

        @Volatile private var connected = false
        @Volatile private var lastBeat = 0L

        /**
         * Erişilebilirlik servisi gerçekten çalışıyor mu? Ayarlardaki "açık" bilgisi yetmez:
         * HyperOS süreci öldürünce servis ayarlarda açık görünür ama hiç çalışmaz.
         */
        fun isAlive(): Boolean =
            connected && SystemClock.elapsedRealtime() - lastBeat < 3 * WATCHDOG_INTERVAL_MS + 1_000L

        /** Otomatik başlatma / pil ayarı ekranlarını tanımak için. */
        val SETUP_WORDS = listOf(
            "otomatik başlat", "autostart", "auto-start", "auto start",
            "pil", "battery", "arka plan", "background", "kısıtlama yok", "no restrictions"
        ).map { normalize(it) }

        /** Kurulum penceresi açıkken bile engellenen ekranlar. */
        val SETUP_FORBIDDEN_WORDS = listOf(
            "durmaya zorla", "zorla durdur", "force stop", "kaldır", "uninstall",
            "verileri temizle", "clear data", "erişilebilirlik", "accessibility",
            "cihaz yönetici", "device admin", "devre dışı bırak"
        ).map { normalize(it) }
        const val BOUNCE_DEBOUNCE_MS = 400L
        const val WATCHDOG_INTERVAL_MS = 2_000L
        const val MAX_MEASURE_GAP_MS = 10_000L
        const val FLUSH_EVERY_MS = 15_000L
        const val WARN_BEFORE_SECONDS = 10 * 60L

        /** Türkçe/İngilizce büyük-küçük harf farklarını yok sayarak karşılaştırma için. */
        fun normalize(t: String): String =
            t.replace('İ', 'i').replace('I', 'i').lowercase(java.util.Locale.ROOT)
                .replace("i\u0307", "i").replace('ı', 'i')

        const val SETTINGS_SCAN_MIN_MS = 600L
        const val FLOATING_SCAN_MIN_MS = 250L
        const val MAX_SCAN_NODES = 600
        const val WIDGET_REFRESH_MS = 60_000L

        /** Ayarlar uygulamaları: açılabilir, yalnızca tehlikeli ekranları engellenir. */
        val SETTINGS_PACKAGES = setOf(
            "com.android.settings",
            "com.miui.securitycenter",
            "com.samsung.android.lool"
        )

        /** Uygulama kaldırma ekranları: koruma sürerken hiç açılamaz. */
        val INSTALLER_PACKAGES = setOf(
            "com.android.packageinstaller",
            "com.google.android.packageinstaller"
        )

        // Ekran yazılarında aranan ifadeler; karşılaştırma büyük-küçük harf ve ı/i farkını yok sayar.
        /** Bu uygulamanın adıyla birlikte görünürse: uygulama bilgisi, erişilebilirlik, izinler. */
        val APP_PAGE_WORDS = listOf(
            "kaldır", "uninstall", "durmaya zorla", "zorla durdur", "force stop",
            "devre dışı", "disable", "kullan", "use ", "kısayol", "shortcut",
            "izin", "permission", "verileri temizle", "depolama", "storage", "clear data",
            "usage access", "display over", "üstünde göster", "üzerinde göster"
        ).map { normalize(it) }
        val USAGE_ACCESS_WORDS = listOf("kullanım erişimi", "kullanım verilerine erişim", "usage access", "usage data access").map { normalize(it) }
        val DEVICE_ADMIN_WORDS = listOf(
            "cihaz yönetici", "device admin", "yönetici uygulama"
        ).map { normalize(it) }
        val DATE_TIME_WORDS = listOf(
            "otomatik tarih", "tarihi ayarla", "saati ayarla", "saati otomatik", "ağ tarafından sağlanan",
            "set time automatically", "automatic date", "set date", "use network-provided time"
        ).map { normalize(it) }
        val RESET_WORDS = listOf(
            "fabrika verilerine", "fabrika ayarlarına", "tüm verileri sil",
            "factory data reset", "factory reset", "erase all data"
        ).map { normalize(it) }
        val DEBUG_WORDS = listOf("usb hata ayıklama", "usb debugging", "kablosuz hata ayıklama", "wireless debugging").map { normalize(it) }

        /**
         * Kilit sırasında da çalışması gereken sistem yardımcıları.
         *
         * Bir ekranda hâlâ grid'e geri atılıyorsan: `adb logcat -s OzgurlukKilidi` çalıştır,
         * "Engellendi: <paket>" satırındaki paket adını buraya ekle.
         */
        val ALWAYS_ALLOWED = setOf(
            // Bildirim çubuğu, hızlı ayarlar, ses/güç menüsü, ekran görüntüsü
            "com.android.systemui",
            // HyperOS / MIUI: ses paneli ve kontrol merkezi bu eklenti paketinden açılır
            "miui.systemui.plugin",
            "com.miui.systemui",
            // Sistem diyalogları ve paylaşım menüsü
            "android",
            "com.android.intentresolver",
            // İzin pencereleri (kamera, mikrofon, konum, bildirim...)
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller",
            "com.lbe.security.miui",
            // Dosya / medya seçiciler (WhatsApp'ta belge, fotoğraf eklemek için)
            "com.google.android.documentsui",
            "com.android.documentsui",
            "com.android.providers.media.module",
            "com.google.android.providers.media.module",
            "com.android.photopicker",
            "com.google.android.photopicker",
            "com.sec.android.app.myfiles",
            // Google Play hizmetleri diyalogları (konum doğruluğu, hesap seçici vb.)
            "com.google.android.gms",
            // Arama ekranı: gelen aramalar kilit yüzünden engellenmemeli
            "com.android.incallui",
            "com.android.server.telecom",
            "com.android.phone",
            "com.google.android.dialer",
            "com.android.dialer",
            "com.samsung.android.incallui",
            "com.samsung.android.dialer",
            // Çalan alarm ekranı
            "com.google.android.deskclock",
            "com.android.deskclock",
            "com.sec.android.app.clockpackage"
        )

        /**
         * Galeri, fotoğraf seçici ve kamera paketleri. Yalnızca serbest bir uygulamanın içinden
         * açılınca serbesttir (bkz. [updateBorrow]); bunlara yüklü uygulamalardan bulunanlar eklenir.
         */
        val KNOWN_MEDIA_PACKAGES = setOf(
            "com.miui.gallery", "com.miui.mediaviewer", "com.miui.mediaeditor", "com.android.camera",
            "com.google.android.apps.photos", "com.google.android.GoogleCamera",
            "com.sec.android.gallery3d", "com.sec.android.app.camera",
            "com.android.gallery3d", "com.oplus.camera", "com.coloros.gallery3d"
        )
    }
}
