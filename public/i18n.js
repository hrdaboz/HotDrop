/* ═══════════════════════════════════════════════════════════════════════
   HotDrop — Bilingual i18n (English LTR & Arabic RTL)
   ═══════════════════════════════════════════════════════════════════════ */
(function (global) {
  'use strict';

  const STRINGS = {
    en: {
      appTitle: 'HotDrop',
      localTag: 'LAN',
      langSwitch: 'العربية',
      langAria: 'Switch language to Arabic',
      installBanner: 'Install HotDrop for instant access',
      installBtn: 'Install',
      reconnectingBanner: 'Connection interrupted. Reconnecting to session…',
      reconnectNow: 'Reconnect',

      // Connection badges
      badgeIdle: 'Ready',
      badgeConnecting: 'Connecting…',
      badgeSignaling: 'Connected',
      badgePeersOne: '1 device',
      badgePeersMany: '{count} devices',
      badgeError: 'Disconnected',

      // Entry / Join fallback screen
      entryTitle: 'Fast Local & P2P File Sharing',
      entrySubtitle: 'Scan a session QR code, open a share link, or join with a session code.',
      joinLabel: 'Session code or link',
      joinPlaceholder: 'e.g. A1B2C3D4',
      joinBtn: 'Join Session',
      orDivider: 'or',
      createSessionBtn: 'Start New Web Session',
      errEmptyCode: 'Enter a valid session code or link',
      errInvalidCode: 'Session code must be at least 6 characters',

      // Device identity & Session strip
      thisDevice: 'This device',
      editNameAria: 'Edit device name',
      editNameTitle: 'Device name',
      editNameHint: 'Visible to other devices in this session',
      saveBtn: 'Save',
      cancelBtn: 'Cancel',
      sessionLabel: 'Session',
      modeLan: 'Local Wi-Fi / LAN',
      modeHotspot: 'Hotspot Direct',
      modeInternet: 'Internet P2P (WebRTC)',
      modeRelay: 'Internet Relay (WS)',
      transportHttp4x: 'HTTP LAN · 4x',
      transportWebrtcDirect: 'WebRTC Direct',
      transportWsBinary: 'WS Binary Relay',
      transportWsJson: 'WS JSON Relay',
      showQrAria: 'Show session QR code',
      copyUrlBtn: 'Copy Link',
      leaveBtn: 'Leave',

      // Browser Landing Screen (strictly 2 primary actions)
      landingTitle: 'Choose what you want to do',
      landingSubtitle: 'Connected to the session. Pick Send or Receive below — you can switch anytime.',
      actionSendTitle: 'SEND FILES',
      actionSendHint: 'Pick photos, videos, or documents',
      actionReceiveTitle: 'RECEIVE FILES',
      actionReceiveHint: 'Wait for incoming files to save',

      // Participants
      participantsTitle: 'Connected Devices',
      participantsEmpty: 'Waiting for other devices to join this session…',
      youSuffix: '(You)',
      roleIdle: 'Connected',
      roleSend: 'Sending',
      roleReceive: 'Receiving',

      // Send mode
      backToHome: 'Back',
      switchToReceive: 'Switch to Receive',
      switchToSend: 'Switch to Send',
      sendTitle: 'Send Files',
      targetLabel: 'Send to:',
      targetAllReceivers: 'All connected ({count})',
      targetNoPeers: 'No other devices connected yet',
      dropTitle: 'Tap to choose files or drop here',
      dropHint: 'Supports multiple files of any type',
      pickFilesBtn: 'Select Files',
      pickFolderBtn: 'Select Folder',
      folderUnsupported: 'Folder selection is not supported by this browser; use Select Files.',
      filesCountOne: '1 file',
      filesCountMany: '{count} files',
      selectionSummary: 'Batch: {count} · {size}',
      chunkBadge: 'Chunk {size}',
      speedEta: '{speed} · ETA {eta}',
      etaCalc: 'calculating…',
      outgoingTitle: 'Outgoing Transfers',

      // Receive mode
      receiveTitle: 'Receive Files',
      receiveReadyTitle: 'Ready to receive files',
      receiveReadySub: 'Keep this page open. Incoming offers will appear below for confirmation.',
      incomingTitle: 'Incoming Transfers',
      offerFrom: 'Offer from {name}',
      storageOpfs: 'OPFS Stream',
      storageMem: 'Memory Buffer',
      storageHttp: 'HTTP Stream',
      verifiedBadge: 'Verified',
      openFileBtn: 'Open',
      acceptBtn: 'Accept',
      declineBtn: 'Decline',
      saveFileBtn: 'Save File',

      // Transfer statuses
      stOffered: 'Pending',
      stSending: 'Sending',
      stReceiving: 'Receiving',
      stPaused: 'Paused',
      stCompleted: 'Done',
      stRejected: 'Declined',
      stCancelled: 'Cancelled',
      stError: 'Failed',
      pauseBtn: 'Pause',
      resumeBtn: 'Resume',
      cancelTransferBtn: 'Cancel',
      clearDoneBtn: 'Clear completed',

      // QR modal
      qrTitle: 'Share Session',
      qrHint: 'Scan this QR code or share the link to join',
      closeBtn: 'Close',

      // Toasts & footer
      toastCopied: 'Session link copied',
      toastCopyFailed: 'Select and copy the link manually',
      toastPeerJoined: '{name} joined the session',
      toastPeerLeft: '{name} left the session',
      toastNoReceivers: 'Wait for another device to connect before sending',
      toastReceived: 'Received: {name}',
      toastSent: 'Sent: {name}',
      toastNameUpdated: 'Device name updated',
      toastSignalingErr: 'Unable to reach session server',
      footerText: 'HotDrop · Direct Local & P2P File Transfer',
      footerOffline: '100% Self-Contained Offline UI'
    },
    ar: {
      appTitle: 'هوت دروب',
      localTag: 'شبكة محلية',
      langSwitch: 'English',
      langAria: 'تبديل اللغة إلى الإنجليزية',
      installBanner: 'ثبّت HotDrop للوصول السريع',
      installBtn: 'تثبيت',
      reconnectingBanner: 'انقطع الاتصال. جارٍ إعادة الاتصال بالجلسة…',
      reconnectNow: 'إعادة الاتصال',

      // Connection badges
      badgeIdle: 'جاهز',
      badgeConnecting: 'جارٍ الاتصال…',
      badgeSignaling: 'متصل',
      badgePeersOne: 'جهاز واحد',
      badgePeersMany: '{count} أجهزة',
      badgeError: 'غير متصل',

      // Entry / Join fallback screen
      entryTitle: 'مشاركة ملفات سريعة محلياً وعبر الإنترنت',
      entrySubtitle: 'امسح رمز QR للجلسة، أو افتح رابط المشاركة، أو أدخل رمز الجلسة.',
      joinLabel: 'رمز الجلسة أو الرابط',
      joinPlaceholder: 'مثال: A1B2C3D4',
      joinBtn: 'انضمام للجلسة',
      orDivider: 'أو',
      createSessionBtn: 'بدء جلسة ويب جديدة',
      errEmptyCode: 'أدخل رمز جلسة أو رابطاً صحيحاً',
      errInvalidCode: 'يجب أن يتكون رمز الجلسة من 6 أحرف على الأقل',

      // Device identity & Session strip
      thisDevice: 'هذا الجهاز',
      editNameAria: 'تعديل اسم الجهاز',
      editNameTitle: 'اسم الجهاز',
      editNameHint: 'يظهر للأجهزة الأخرى في هذه الجلسة',
      saveBtn: 'حفظ',
      cancelBtn: 'إلغاء',
      sessionLabel: 'الجلسة',
      modeLan: 'واي فاي محلي / LAN',
      modeHotspot: 'نقطة اتصال مباشرة',
      modeInternet: 'إنترنت مباشر (WebRTC)',
      modeRelay: 'مرحل الإنترنت (WS)',
      transportHttp4x: 'HTTP محلي · 4x',
      transportWebrtcDirect: 'WebRTC مباشر',
      transportWsBinary: 'مرحل WS الثنائي',
      transportWsJson: 'مرحل WS (JSON)',
      showQrAria: 'عرض رمز QR للجلسة',
      copyUrlBtn: 'نسخ الرابط',
      leaveBtn: 'مغادرة',

      // Browser Landing Screen (strictly 2 primary actions)
      landingTitle: 'اختر ما تريد القيام به',
      landingSubtitle: 'أنت متصل بالجلسة. اختر الإرسال أو الاستلام أدناه ويمكنك التبديل في أي وقت.',
      actionSendTitle: 'إرسال ملفات',
      actionSendHint: 'اختر صوراً أو فيديو أو مستندات',
      actionReceiveTitle: 'استلام ملفات',
      actionReceiveHint: 'انتظر الملفات الواردة لحفظها',

      // Participants
      participantsTitle: 'الأجهزة المتصلة',
      participantsEmpty: 'بانتظار انضمام أجهزة أخرى إلى هذه الجلسة…',
      youSuffix: '(أنت)',
      roleIdle: 'متصل',
      roleSend: 'يُرسل',
      roleReceive: 'يستقبل',

      // Send mode
      backToHome: 'رجوع',
      switchToReceive: 'التبديل إلى الاستلام',
      switchToSend: 'التبديل إلى الإرسال',
      sendTitle: 'إرسال الملفات',
      targetLabel: 'إرسال إلى:',
      targetAllReceivers: 'جميع الأجهزة المتصلة ({count})',
      targetNoPeers: 'لا توجد أجهزة أخرى متصلة بعد',
      dropTitle: 'اضغط لاختيار الملفات أو اسحبها هنا',
      dropHint: 'يدعم إرسال عدة ملفات من أي نوع',
      pickFilesBtn: 'اختيار ملفات',
      pickFolderBtn: 'اختيار مجلد',
      folderUnsupported: 'اختيار المجلدات غير مدعوم في هذا المتصفح؛ استخدم اختيار ملفات.',
      filesCountOne: 'ملف واحد',
      filesCountMany: '{count} ملفات',
      selectionSummary: 'الدفعة: {count} · {size}',
      chunkBadge: 'حجم الجزء {size}',
      speedEta: '{speed} · المتبقي {eta}',
      etaCalc: 'جارٍ الحساب…',
      outgoingTitle: 'الملفات الصادرة',

      // Receive mode
      receiveTitle: 'استلام الملفات',
      receiveReadyTitle: 'جاهز لاستلام الملفات',
      receiveReadySub: 'أبقِ هذه الصفحة مفتوحة. ستظهر الطلبات الواردة أدناه لتأكيدها.',
      incomingTitle: 'الملفات الواردة',
      offerFrom: 'طلب إرسال من {name}',
      storageOpfs: 'تدفق OPFS',
      storageMem: 'ذاكرة مؤقتة',
      storageHttp: 'تدفق HTTP',
      verifiedBadge: 'تم التحقق',
      openFileBtn: 'فتح',
      acceptBtn: 'قبول',
      declineBtn: 'رفض',
      saveFileBtn: 'حفظ الملف',

      // Transfer statuses
      stOffered: 'معلّق',
      stSending: 'جارٍ الإرسال',
      stReceiving: 'جارٍ الاستلام',
      stPaused: 'متوقف مؤقتاً',
      stCompleted: 'مكتمل',
      stRejected: 'مرفوض',
      stCancelled: 'ملغى',
      stError: 'فشل',
      pauseBtn: 'إيقاف مؤقت',
      resumeBtn: 'استئناف',
      cancelTransferBtn: 'إلغاء',
      clearDoneBtn: 'مسح المكتمل',

      // QR modal
      qrTitle: 'مشاركة الجلسة',
      qrHint: 'امسح رمز QR أو شارك الرابط للانضمام',
      closeBtn: 'إغلاق',

      // Toasts & footer
      toastCopied: 'تم نسخ رابط الجلسة',
      toastCopyFailed: 'حدّد الرابط وانسخه يدوياً',
      toastPeerJoined: 'انضم {name} إلى الجلسة',
      toastPeerLeft: 'غادر {name} الجلسة',
      toastNoReceivers: 'انتظر اتصال جهاز آخر قبل الإرسال',
      toastReceived: 'تم استلام: {name}',
      toastSent: 'تم إرسال: {name}',
      toastNameUpdated: 'تم تحديث اسم الجهاز',
      toastSignalingErr: 'تعذّر الوصول إلى خادم الجلسة',
      footerText: 'هوت دروب · نقل ملفات مباشر محلياً وعبر الإنترنت',
      footerOffline: 'واجهة مستقلة تعمل دون إنترنت \u200E100%'
    }
  };

  let currentLang = 'en';

  function detectInitialLang() {
    try {
      const urlParams = new URLSearchParams(global.location.search);
      const paramLang = urlParams.get('lang');
      if (paramLang === 'ar' || paramLang === 'en') return paramLang;
      const saved = global.localStorage && global.localStorage.getItem('hotdrop_lang');
      if (saved === 'ar' || saved === 'en') return saved;
    } catch (_) {}
    const navLang = (global.navigator && global.navigator.language) || 'en';
    return navLang.toLowerCase().startsWith('ar') ? 'ar' : 'en';
  }

  function t(key, vars) {
    const dict = STRINGS[currentLang] || STRINGS.en;
    let str = dict[key] !== undefined ? dict[key] : (STRINGS.en[key] || key);
    if (vars) {
      for (const [k, v] of Object.entries(vars)) {
        str = str.replace(new RegExp(`\\{${k}\\}`, 'g'), String(v));
      }
    }
    return str;
  }

  function applyTranslations() {
    const html = document.documentElement;
    html.lang = currentLang;
    html.dir = currentLang === 'ar' ? 'rtl' : 'ltr';

    document.querySelectorAll('[data-i18n]').forEach(el => {
      const key = el.getAttribute('data-i18n');
      el.textContent = t(key);
    });
    document.querySelectorAll('[data-i18n-placeholder]').forEach(el => {
      const key = el.getAttribute('data-i18n-placeholder');
      el.setAttribute('placeholder', t(key));
    });
    document.querySelectorAll('[data-i18n-aria]').forEach(el => {
      const key = el.getAttribute('data-i18n-aria');
      el.setAttribute('aria-label', t(key));
    });
  }

  function setLanguage(lang) {
    if (lang !== 'en' && lang !== 'ar') return;
    currentLang = lang;
    try {
      if (global.localStorage) global.localStorage.setItem('hotdrop_lang', lang);
    } catch (_) {}
    applyTranslations();
    if (typeof global.onHotDropLangChange === 'function') {
      global.onHotDropLangChange(lang);
    }
  }

  function toggleLanguage() {
    setLanguage(currentLang === 'en' ? 'ar' : 'en');
  }

  function getLanguage() {
    return currentLang;
  }

  currentLang = detectInitialLang();

  global.HotDropI18n = {
    t,
    setLanguage,
    toggleLanguage,
    getLanguage,
    applyTranslations,
    STRINGS
  };
})(window);
