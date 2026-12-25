# Java Hierarchy Inspector (`jhier`)

Ferramenta CLI standalone (**Fat JAR**) que lê o bytecode (`.class`) de **qualquer projeto Java** e gera um relatório **HTML interativo 100% offline** contendo:

- **Diagrama UML em camadas** (Interfaces → Abstratas → Concretas) com pan/zoom, busca, filtros e origem de cada método (`[Raiz]`, `[InterfaceFilha]`, `↻ Override`, `↑ Herdado`, `próprio`).
- **Matriz de Métodos** (Contratos × Implementações) para apoiar decisões de refatoração.
- **Grafo de Chamadas (Call Graph)** interno entre os métodos da hierarquia.
- **Exportação Mermaid** pronta para copiar e colar em PRs ou documentação.

---

## Guias de Instalação e Uso por Plataforma

Escolha o guia do seu sistema operacional:

- 🍎 **[macOS — README-MACOS.md](./README-MACOS.md)**
- 🐧 **[Linux — README-LINUX.md](./README-LINUX.md)**
- 🪟 **[Windows — README-WINDOWS.md](./README-WINDOWS.md)**

---

## Pré-requisitos

- **Java 17+** instalado para executar o `jhier.jar`.
- **Maven 3.8+** (apenas se você quiser recompilar o JAR a partir do código-fonte).

---

## Como recompilar o Fat JAR

```bash
mvn clean package
```

O Fat JAR autocontido (com o ASM embutido) será gerado em:
`target/jhier.jar`

Você pode copiar esse único arquivo `jhier.jar` para qualquer computador com Java 17 — não precisa levar o restante do código-fonte nem baixar bibliotecas extras.

---

## Referência rápida de opções

| Opção | Descrição |
| :--- | :--- |
| `-l`, `--list` | Lista interfaces e classes abstratas que possuem subtipos no projeto |
| `-r`, `--root <nome>` | Interface ou classe raiz (nome simples ou completo/FQN) |
| `-c`, `--classes <dir>` | Pasta de `.class` (padrão: detecta `target/classes` ou `build/classes/java/main`) |
| `-p`, `--pkg <prefixo>` | Filtra o pacote para `--list` e para chamadas internas (*call graph*) |
| `-o`, `--out <arquivo>` | Caminho do HTML gerado (padrão: `jhier-reports/hierarchy-<Nome>.html`) |
| `--open` | Abre o relatório HTML automaticamente no navegador padrão |
| `-h`, `--help` | Exibe a ajuda completa |
