package org.devops.kustomize

class Utils implements Serializable {

  def steps
  Utils(steps) { this.steps = steps }

  String ensureDotGit(String url) {
    if (!url) return url
    return url.endsWith('.git') ? url : (url + '.git')
  }

  void write(String path, String content) {
    steps.writeFile file: path, text: content
  }

  String tmpl(String pathInResources, Map vars = [:]) {
    def raw = steps.libraryResource(pathInResources)
    return substitute(raw, vars)
  }

  String substitute(String text, Map vars) {
    String out = text
    vars.each { k, v ->
      // replace {{key}} occurrences
      out = out.replaceAll("\\{\\{\\s*${java.util.regex.Pattern.quote(k)}\\s*\\}\\}", java.util.regex.Matcher.quoteReplacement("${v}"))
    }
    return out
  }

}
