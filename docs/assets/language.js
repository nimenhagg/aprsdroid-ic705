(function () {
  const select = document.getElementById('language-select');
  const preferenceKey = 'aprsdroid-website-language';
  const socialLocales = {
    'zh-CN': 'zh_CN',
    'zh-TW': 'zh_TW',
    en: 'en_US',
    ja: 'ja_JP',
    de: 'de_DE',
    es: 'es_ES'
  };
  const hasLocale = (locale) => Object.prototype.hasOwnProperty.call(websiteTranslations, locale);
  const translatableText = Array.from(document.querySelectorAll('[data-i18n]'), (element) => ({
    element,
    key: element.dataset.i18n,
    inlineElements: Array.from(element.children)
  }));

  function browserLocale() {
    const preferred = navigator.languages?.length ? navigator.languages : [navigator.language];
    for (const tag of preferred) {
      if (!tag) continue;
      const [language, ...subtags] = tag.toLowerCase().split('-');
      if (language === 'zh') {
        const extensionStart = subtags.findIndex((part) => part.length === 1);
        const qualifiers = extensionStart === -1 ? subtags : subtags.slice(0, extensionStart);
        if (qualifiers.includes('hant')) return 'zh-TW';
        if (qualifiers.includes('hans')) return 'zh-CN';
        return qualifiers.some((part) => ['tw', 'hk', 'mo'].includes(part)) ? 'zh-TW' : 'zh-CN';
      }
      if (hasLocale(language)) return language;
    }
    return 'en';
  }

  function translateText(element, message, inlineElements) {
    const parts = message.split(/\{(\d+)\}/);
    // Move the original elements so links, emphasis and code stay in the shared markup.
    element.replaceChildren(...parts.map((part, index) =>
      index % 2 ? inlineElements[Number(part)] : part
    ));
  }

  function applyLanguage() {
    const locale = select.value === 'auto' ? browserLocale() : select.value;
    const messages = websiteTranslations[locale];
    document.documentElement.lang = locale;

    translatableText.forEach(({ element, key, inlineElements }) => {
      translateText(element, messages[key], inlineElements);
    });
    for (const [key, attribute] of [['label', 'aria-label'], ['title', 'title'], ['alt', 'alt']]) {
      document.querySelectorAll('[data-i18n-' + key + ']').forEach((element) => {
        element.setAttribute(attribute, messages[element.getAttribute('data-i18n-' + key)]);
      });
    }

    document.querySelector('meta[name="description"]').content = messages.description;
    document.querySelector('meta[property="og:title"]').content = messages.ogTitle;
    document.querySelector('meta[property="og:description"]').content = messages.ogDescription;
    document.querySelector('meta[property="og:locale"]').content = socialLocales[locale];
  }

  try {
    const saved = localStorage.getItem(preferenceKey);
    if (hasLocale(saved)) select.value = saved;
  } catch (error) {
    // Storage can be unavailable. Language selection still applies for this visit.
  }
  applyLanguage();
  select.hidden = false;

  select.addEventListener('change', () => {
    try {
      if (select.value === 'auto') localStorage.removeItem(preferenceKey);
      else localStorage.setItem(preferenceKey, select.value);
    } catch (error) {
      // The selection also works with browser storage disabled.
    }
    applyLanguage();
  });

  window.addEventListener('languagechange', () => {
    if (select.value === 'auto') applyLanguage();
  });
})();
