(function () {
  try {
    var saved = localStorage.getItem("obstrix-theme");
    var useDark = saved === "dark";
    document.documentElement.classList.toggle("dark", useDark);
  } catch (e) {
    document.documentElement.classList.remove("dark");
  }
})();
