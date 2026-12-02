// SPDX-License-Identifier: MIT
(() => {
  function savedTheme() {
    try {
      const value = localStorage.getItem("theme");
      if (value === "dark" || value === "light") return value;
    } catch {
      // The system setting remains available when browser storage is blocked.
    }
    return "system";
  }

  function apply(theme) {
    document.documentElement.dataset.theme = theme;
    const select = document.querySelector(".theme select");
    if (select) select.value = theme;
  }

  apply(savedTheme());
  document.addEventListener("DOMContentLoaded", () => {
    const label = document.querySelector(".theme");
    const select = label.querySelector("select");
    select.value = document.documentElement.dataset.theme;
    label.hidden = false;
    select.addEventListener("change", () => {
      apply(select.value);
      try {
        localStorage.setItem("theme", select.value);
      } catch {
        // Keep the selection active on this page.
      }
    });
  });

  window.addEventListener("storage", (event) => {
    if (event.key === "theme" || event.key === null) apply(savedTheme());
  });
})();
