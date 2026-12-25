# Guia de Uso no macOS (`jhier`)

## Pré-requisitos
- **Java 17+** instalado (`java -version`).
- O arquivo `jhier.jar` gerado em `target/jhier.jar` (para gerar: `mvn clean package`).

---

## Opção 1 — Criar um alias no Zsh (Recomendada)

No macOS, o terminal padrão é o **Zsh**, cujo arquivo de configuração é `~/.zshrc`.

1. Adicione o alias ao `~/.zshrc` (ajuste o caminho se você mover o JAR para outra pasta):

```bash
echo "alias jhier='java -jar /Users/taliberti/Development/Personal/java-hierarchy-inspector/target/jhier.jar'" >> ~/.zshrc
```

2. Recarregue a configuração do terminal:

```bash
source ~/.zshrc
```

3. Teste se funcionou:

```bash
jhier --help
```

---

## Opção 2 — Usar sem alias

Você sempre pode chamar o JAR diretamente:

```bash
java -jar /Users/taliberti/Development/Personal/java-hierarchy-inspector/target/jhier.jar --help
```

---

## Como usar em qualquer projeto Java

1. Entre na **raiz** do projeto Java e garanta que ele esteja compilado:

```bash
cd /caminho/do/seu-projeto
mvn compile
# ou, se for Gradle:
# ./gradlew classes
```

2. Liste as hierarquias disponíveis no projeto:

```bash
jhier --list
```

3. Gere e abra o relatório HTML no navegador para a interface/classe desejada:

```bash
jhier --root MinhaInterface --open
```

O arquivo será criado automaticamente em `jhier-reports/hierarchy-MinhaInterface.html`.

> **Dica (IntelliJ IDEA):** evite salvar relatórios dentro de `target/`, pois o servidor embutido do IntelliJ retorna 404 para pastas excluídas pelo Maven. A pasta padrão `jhier-reports/` já funciona tanto via `--open` quanto clicando direto na IDE.
