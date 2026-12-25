# Guia de Uso no Linux (`jhier`)

## Pré-requisitos
- **Java 17+** instalado (`java -version`).
- O arquivo `jhier.jar` gerado em `target/jhier.jar` (para gerar: `mvn clean package`).

---

## Opção 1 — Criar um alias no shell (Bash ou Zsh)

Descubra qual shell você usa com `echo $SHELL`.

### Se você usa **Bash** (padrão na maioria das distros Linux)
```bash
echo "alias jhier='java -jar /caminho/para/java-hierarchy-inspector/target/jhier.jar'" >> ~/.bashrc
source ~/.bashrc
```

### Se você usa **Zsh**
```bash
echo "alias jhier='java -jar /caminho/para/java-hierarchy-inspector/target/jhier.jar'" >> ~/.zshrc
source ~/.zshrc
```

---

## Opção 2 — Criar um comando executável em `~/.local/bin` (funciona em qualquer shell/IDE)

```bash
mkdir -p ~/.local/bin
cat << 'EOF' > ~/.local/bin/jhier
#!/usr/bin/env bash
exec java -jar /caminho/para/java-hierarchy-inspector/target/jhier.jar "$@"
EOF
chmod +x ~/.local/bin/jhier
```

*(Certifique-se de que `~/.local/bin` esteja no seu `PATH`.)*

---

## Como usar em qualquer projeto Java

1. Entre na **raiz** do projeto Java e compile-o:

```bash
cd /caminho/do/seu-projeto
mvn compile
# ou, se for Gradle:
# ./gradlew classes
```

2. Liste as hierarquias disponíveis:

```bash
jhier --list
```

3. Gere e abra o relatório HTML (usa `xdg-open` no Linux):

```bash
jhier --root MinhaInterface --open
```

O arquivo será salvo automaticamente em `jhier-reports/hierarchy-MinhaInterface.html`.
