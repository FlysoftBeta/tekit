window.__METACUBEXD_CONFIG__ = {
  defaultBackendURL: '',
  githubToken: '',
}

// index.html loads this before the app reads its settings.
if (localStorage.getItem('theme') === null) {
  localStorage.setItem('theme', 'corporate')
}
