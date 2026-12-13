// Applies the saved theme before the stylesheet loads, so a chosen theme does not flash the other one.
// It is a separate file because the server allows scripts from its own files only.
try {
  var savedTheme = localStorage.getItem("lupa.theme");
  if (savedTheme === "light" || savedTheme === "dark") { document.documentElement.dataset.theme = savedTheme; }
} catch (ignored) { /* follow the system setting */ }
