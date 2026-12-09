#!/usr/bin/env python3
"""Generate /user/pt_dict.bin: compact Brazilian Portuguese swipe dictionary for Fit3 kbd.c.

Binary format (little-endian):
  Header (8 bytes):
    magic:  4 bytes  "PTD1"
    count:  u16      number of words
    rsv:    u16      0
  Records (repeated `count` times, packed):
    u8 utf8_len      byte length of UTF-8 word (1..24)
    u8 ascii_len     length of normalized ASCII a-z word (2..20)
    u8 rank          frequency rank 0 (most common) .. 255
    u8 utf8[utf8_len]
    u8 ascii[ascii_len]
"""
import os, struct, unicodedata

# High-frequency everyday Brazilian Portuguese chat & reply vocabulary (ordered roughly by frequency)
RAW_WORDS = """
sim nao não ok blz beleza tá ta bom boa bem mal olá ola oi opa eai tudo nada
eu tu ele ela nos nós eles elas você voce vocês voces meu minha meus minhas
seu sua seus suas nosso nossa dele dela mim comigo contigo
que quem qual quais onde quando como porque porquê quanto quantos
com sem para pra pro pelo pela pelos pelas sobre entre até ate desde após apos
mas porém porem pois então entao também tambem ainda já ja só so mesmo mesma
muito muita muitos muitas pouco pouca mais menos quase sempre nunca talvez
aqui ali lá la aí ai perto longe dentro fora cima baixo frente atrás atras
hoje amanhã amanha ontem agora depois antes cedo tarde noite dia manhã manha
hora horas minuto minutos segundo segundos semana mês mes ano anos
estou tô to está esta tá estamos estão estao estava tava estive estarei
sou é eh somos são sao era fui foi vai vou vamos vão vao indo ir fui
tenho tem temos têm tinha tive terei ter
faço faco faz fazemos fazem fez fiz fazer fazendo feito pronta pronto
posso pode podemos podem pude podia poder consigo consegue conseguir
quero quer queremos querem queria quis querer preciso precisa precisar
sei sabe sabemos sabem sabia soube saber acho acha achar penso pensa pensar
vejo vê ve vemos veem vi viu ver olhar olha olhando
falo fala falamos falam falei falar falando digo diz disse dizer
chego chega chegamos chegam cheguei chegar chegando saio sai saímos saem saí sair saindo
passo passa passei passar passando volto volta voltei voltar voltando
espero espera esperei esperar esperando fico fica fiquei ficar ficando
levo leva levei levar levando trago traz trouxe trazer trazendo
mando manda mandei mandar mandando envio envia enviei enviar enviando
ligo liga liguei ligar ligando chamo chama chamei chamar chamando
pego pega peguei pegar pegando compro compra comprei comprar comprando
pago paga paguei pagar pagando como come comi comer comendo bebo bebe bebi beber
durmo dorme dormi dormir dormindo acordo acorda acordei acordar
trabalho trabalha trabalhei trabalhar trabalhando estudo estuda estudei estudar
ando anda andei andar andando corro corre corri correr dirigindo dirigir
entro entra entrei entrar entrando abro abre abri abrir fecho fecha fechei fechar
ajudo ajuda ajudei ajudar preciso precisa precisamos precisam
gosto gosta gostei gostar amo ama amei amar adoro adora adorei adorar
obrigado obrigada valeu vlw desculpa desculpe perdão perdao parabéns parabens
favor porfavor tranquilo tranquila combinado perfeito ótimo otimo excelente legal massa show
certo certa errado errada verdade mentira sério serio claro lógico logico
calma rápido rapido devagar logo jájá jaja já-já
casa apartamento quarto sala cozinha banheiro porta chave
trabalho escritório escritorio empresa chefe reunião reuniao projeto tarefa
escola faculdade aula prova curso livro caderno
carro moto ônibus onibus metrô metro trem uber táxi taxi trânsito transito
rua avenida praça praca esquina semáforo semaforo posto estacionamento
mercado supermercado padaria farmácia farmacia banco correio shopping loja
restaurante lanchonete bar café cafe almoço almoco jantar lanche água agua
comida pizza hambúrguer hamburguer arroz feijão feijao carne frango pão pao leite
celular telefone bateria carregador cabo fone relógio relogio pulseira
internet wifi sinal mensagem áudio audio vídeo video foto ligação ligacao
dinheiro pix cartão cartao conta boleto nota preço preco barato caro
saúde saude médico medico hospital remédio remedio dor febre cansado cansada
feliz alegre triste bravo brava preocupado preocupada ocupado ocupada livre
amigo amiga amigos amigas família familia mãe mae pai filho filha irmão irmao irmã irma
marido esposa namorado namorada amor vida gente pessoal turma galera
nome endereço endereco número numero senha código codigo link mapa rota
destino caminho saída saida entrada chegada atraso atrasado atrasada
frio calor chuva sol vento tempo clima nuvem
segunda terça terca quarta quinta sexta sábado sabado domingo feriado
janeiro fevereiro março marco abril maio junho julho agosto setembro outubro novembro dezembro
um uma dois duas três tres quatro cinco seis sete oito nove dez
onze doze treze quatorze quinze vinte trinta quarenta cinquenta cem mil
primeiro primeira segundo segunda terceiro terceira último ultimo última ultima
grande pequeno pequena novo nova velho velha alto alta baixo baixa
bonito bonita feio feia fácil facil difícil dificil importante urgente
melhor pior igual diferente possível possivel impossível impossivel
aberto aberta fechado fechada cheio cheia vazio vazia limpo limpa sujo suja
quente gelado gelada doce salgado forte fraco leve pesado
branco preto azul verde vermelho amarelo cinza rosa roxo laranja marrom
deixa deixo deixar para parar parei pare espera espere aguarda aguarde
vem venha vamos bora partiu beleza tranquilo combinado fechado
avisa aviso avisar avisei lembra lembro lembrar lembrei esquece esqueci esquecer
confirma confirmo confirmar confirmei cancela cancelo cancelar cancelei
marca marco marcar marquei agenda agendar agendado
resolve resolvo resolver resolvi termina termino terminar terminei
começa começo começar comecei continua continuo continuar continuei
muda mudo mudar mudei troca troco trocar troquei
olha olhe veja escuta ouve ouvi ouvir entendi entendo entender
concordo discordo aceito recuso prefiro escolho decido
precisando esperando chegando saindo voltando passando indo vindo
almocando almoçando jantando trabalhando estudando dirigindo caminhando correndo
dormindo descansando tomando banho pronto pronta prontaço
demora demorando rápido rapidinho minutinho segundinho
exatamente exatamente isso mesmo verdade concordo total
que pena que bom que legal nossa uau caramba eita vixe puxa
beijo beijos abraço abraco abraços abracos tchau até logo até mais
bom dia boa tarde boa noite tudo bem tudo certo tudo ótimo
já estou indo já cheguei estou chegando estou saindo estou no caminho
não posso agora te ligo depois me liga quando puder
pode deixar sem problema de nada por nada imagina disponha
onde você está que horas você chega já está aí
to chegando to saindo to indo to aqui to ocupada to ocupado
""".split()

def normalize_ascii(w: str) -> str:
    nfkd = unicodedata.normalize("NFKD", w.lower())
    return "".join(ch for ch in nfkd if "a" <= ch <= "z")

def main():
    seen = {}
    ordered = []
    for idx, raw in enumerate(RAW_WORDS):
        w = raw.strip().lower()
        if not w:
            continue
        norm = normalize_ascii(w)
        if len(norm) < 2 or len(norm) > 20:
            continue
        utf8_b = w.encode("utf-8")
        if len(utf8_b) > 24:
            continue
        # Prefer accented form if both unaccented and accented appear
        if norm in seen:
            prev_i = seen[norm]
            if any(ord(c) > 127 for c in w) and not any(ord(c) > 127 for c in ordered[prev_i][0]):
                ordered[prev_i] = (w, norm, ordered[prev_i][2])
            continue
        rank = min(255, int(idx * 255 / max(1, len(RAW_WORDS))))
        seen[norm] = len(ordered)
        ordered.append((w, norm, rank))

    out_path = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "local", "pt_dict.bin")
    os.makedirs(os.path.dirname(out_path), exist_ok=True)
    buf = bytearray()
    buf += b"PTD1"
    buf += struct.pack("<HH", len(ordered), 0)
    for w, norm, rank in ordered:
        wb = w.encode("utf-8")
        ab = norm.encode("ascii")
        buf += struct.pack("<BBB", len(wb), len(ab), rank)
        buf += wb
        buf += ab
    with open(out_path, "wb") as f:
        f.write(buf)
    print(f"wrote {out_path}: {len(ordered)} words, {len(buf)} bytes")

if __name__ == "__main__":
    main()
