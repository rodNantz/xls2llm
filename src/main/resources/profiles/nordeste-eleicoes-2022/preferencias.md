### Preferências de codificação da pesquisadora

- Não infira apoio político: ser contra um candidato não significa apoiar o outro.
- Marque apoio a Lula ou Bolsonaro somente quando houver manifestação explícita no comentário.
- Não descarte ataque ou defesa só por ser sutil ou indireto.
- Considere ironia, implicação, contraste, voto, migração e recursos naturais como pistas quando
  o próprio texto ligar claramente a região ou seus habitantes à avaliação.
- Não invente contexto. Se a leitura depender de contexto ausente, marque ambiguidade e explique.
- Use V1=9 somente quando não for possível identificar ataque nem defesa após leitura atenta.
- Em V1.2, quando coexistirem os enquadramentos 4, 3 e/ou 1, priorize primeiro 4, depois 3,
  depois 1. A hierarquia compara resposta ofensiva/revanchismo (4), denúncia jurídica (3) e
  orgulho (1). Ela reflete o interesse no tom incivil das conversações; orgulho é mais genérico.
- Aplique a hierarquia somente se esses enquadramentos coexistirem; ela não inclui V1.2=2.
- Caso contrário, escolha o enquadramento predominante. Justifique e sinalize ambiguidade real.

### Exemplos de referência conferidos no golden set

Os códigos abaixo reproduzem as decisões da amostra de referência. Os trechos foram abreviados;
use-os para calibrar o julgamento, não como gatilhos lexicais automáticos.

#### Defesa e enquadramentos coexistentes

- **Golden: V1=1, V1.2=4, V2=1, V2.1=6, V3=0.** Trechos: “Deixem o nordeste votar!”,
  “Golpe de estado” e insulto dirigido a Bolsonaro.
  Coexistem defesa do direito de votar/denúncia (V1.2=3) e resposta ofensiva (V1.2=4);
  o golden prioriza 4. A menção a Lula não é, por si só, apoio a Lula (V3=0).
- **Golden: V1=1, V1.2=4, V2=1, V2.1=6, V3=0.** Trecho: “O capim que o Bozo ofereceu pro
  povo do nordeste [...] Tadinha, tá passando fome?”
  A resposta ofensiva dirigida a Bolsonaro predomina no golden; não converter a referência
   à fome em ataque do comentário ao Nordeste.
- **Golden: V1=1, V1.2=3, V2=1, V2.1=7, V3=0.** O comentário denuncia tentativa de sabotar
  a votação no Nordeste e nomeia Bolsonaro,
  Anderson Torres e ações institucionais. O golden codifica V1.2=3 e V2.1=7 (políticos/
  instituições); a simples presença de um candidato não determina o adversário predominante.

#### V2.1 — identificar o alvo, não apenas nomes mencionados

- **Golden V2.1=6 (Bolsonaro):** “capim que o Bozo ofereceu”.
- **Golden V2.1=7 (políticos/instituições):** a denúncia trata
  da ação atribuída a autoridades e nomeia mais de um agente.
- **Golden V2.1=5 (Lula):** “estado com 70% de votos no ladrão”.
  É um caso dependente do contexto eleitoral; não generalizar que “ladrão” sempre significa
  Lula. Se o alvo não puder ser identificado pelo próprio comentário, sinalizar ambiguidade.

#### V3 — apoio explícito e casos neutros/limítrofes

- **Apoio explícito a Lula — golden V3=2:** “É 13, é Lula!”.
- **Apoio explícito a Bolsonaro — golden V3=1:** “o melhor
  presidente é o @jairbolsonaro”.
- **Crítica a Bolsonaro sem apoio explícito ao outro — golden V3=0:**
  questiona Bolsonaro sobre a atuação da PRF e o voto no Nordeste. A crítica não basta para
  codificar apoio a Lula.
- **Menção crítica aos dois sem declaração de apoio — golden V3=0:** “nem @LulaOficial nem
  @jairbolsonaro trouxeram água pro nordeste”.
- **Limítrofe — golden V3=1:** “Lula presidente do nordeste [...]
  Bolsonaro presidente do Brasil”. O golden lê o contraste como favorável a Bolsonaro.
  Como a frase também pode ser descritiva/irônica, não usar esse padrão isoladamente como
  prova de apoio; avaliar o sentido do comentário inteiro e marcar revisão se necessário.

#### Exceção do golden a reconciliar com a regra estrutural

- O exemplo “O bolsonaro tá odiando o nordeste [...] `#LulaPresidente`”: o golden registra
  V1=9 e V3=2, enquanto
  a regra estrutural do perfil determina V3=9 quando V1=9. Este registro é inconsistente
  com a regra estrutural vigente; não o use como exemplo normativo até a decisão metodológica
  ser reconciliada. Preserve o conflito para revisão, sem alterar o golden automaticamente.
