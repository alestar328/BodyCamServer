// AeriaDescarga — copia la evidencia de una bodycam a un disco del PC al enchufarla.
//
// La bodycam no puede escribir en los discos del PC (por USB el anfitrión es el PC),
// así que la copia la hace este programa, que vive en la bandeja del sistema:
//
//   1. Cada pocos segundos mira "Este equipo" por si hay un aparato portátil (MTP)
//      con una carpeta FalconOne/. Eso es una bodycam.
//   2. Lee FalconOne/descarga_pc.json, el índice que la unidad publica al enchufarla
//      (DescargaPc.kt): BWC y cada .fev con su tamaño y SHA-256.
//   3. La primera vez pregunta "¿Dónde quieres que se guarden los archivos?" y recuerda
//      el disco por su número de serie de volumen (no por la letra, que cambia).
//      Si ese disco no está, vuelve a preguntar. "Cambiar disco de destino" en el menú.
//   4. Copia cada .fev a <disco>\Evidencias Bodycam\<BWC>\<ruta>, primero a una carpeta
//      .parcial y, solo si el SHA-256 coincide con el del índice, a su sitio.
//   5. Apunta cada copia en registro_descargas.csv, en la carpeta de destino.
//
// Solo se copian los .fev (cifrados) que están en el índice. Sin un índice de formato 2
// no se copia nada: es el que deja fuera los incidentes sin cerrar, que pueden tener un
// .fev de solo un trozo del vídeo. No se borra nada de la bodycam.
//
// Compilar: build.cmd (usa el csc de .NET Framework 4, que trae Windows; C# 5).
// Probar sin unidad: AeriaDescarga.exe --origen <carpeta tipo FalconOne> --destino <carpeta> --una-vez

using System;
using System.Collections.Generic;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;
using System.Windows.Forms;
using Microsoft.Win32;

namespace AeriaDescarga
{
    static class Programa
    {
        [STAThread]
        static int Main(string[] args)
        {
            Opciones op = Opciones.Leer(args);

            if (op.UnaVez)
            {
                // Modo de prueba: un solo pase, sin bandeja. Devuelve 0 si todo se verificó.
                Motor motor = new Motor(Config.Cargar(), op, null);
                return motor.PaseUnico() ? 0 : 1;
            }

            bool nuevo;
            using (Mutex m = new Mutex(true, "AeriaDescarga.unica", out nuevo))
            {
                if (!nuevo) return 0;  // ya hay uno en la bandeja
                Application.EnableVisualStyles();
                Application.SetCompatibleTextRenderingDefault(false);
                Application.Run(new Bandeja(op));
            }
            return 0;
        }
    }

    class Opciones
    {
        public string Origen;   // carpeta local que hace de FalconOne (pruebas)
        public string Destino;  // carpeta raíz forzada (pruebas)
        public bool UnaVez;

        public static Opciones Leer(string[] a)
        {
            Opciones o = new Opciones();
            for (int i = 0; i < a.Length; i++)
            {
                if (a[i] == "--origen" && i + 1 < a.Length) o.Origen = a[++i];
                else if (a[i] == "--destino" && i + 1 < a.Length) o.Destino = a[++i];
                else if (a[i] == "--una-vez") o.UnaVez = true;
            }
            return o;
        }
    }

    // ── Configuración ────────────────────────────────────────────────────────────

    class Config
    {
        public string VolumenSerie;   // "1A2B3C4D"; null = sin elegir todavía
        public string VolumenNombre;  // lo que se enseña al usuario
        public string Carpeta = "Evidencias Bodycam";

        public static string Dir
        {
            get
            {
                return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "AeriaDescarga");
            }
        }

        static string Fichero { get { return Path.Combine(Dir, "config.json"); } }

        public static Config Cargar()
        {
            try
            {
                if (File.Exists(Fichero))
                    return new JavaScriptSerializer().Deserialize<Config>(File.ReadAllText(Fichero, Encoding.UTF8));
            }
            catch (Exception e) { Log.Escribir("config ilegible, se empieza de cero: " + e.Message); }
            return new Config();
        }

        public void Guardar()
        {
            Directory.CreateDirectory(Dir);
            string tmp = Fichero + ".tmp";
            File.WriteAllText(tmp, new JavaScriptSerializer().Serialize(this), Encoding.UTF8);
            if (File.Exists(Fichero)) File.Delete(Fichero);
            File.Move(tmp, Fichero);
        }
    }

    static class Log
    {
        static readonly object cerrojo = new object();

        public static void Escribir(string texto)
        {
            lock (cerrojo)
            {
                try
                {
                    Directory.CreateDirectory(Config.Dir);
                    File.AppendAllText(Path.Combine(Config.Dir, "aeria-descarga.log"),
                        DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss") + "  " + texto + Environment.NewLine, Encoding.UTF8);
                }
                catch { }
                Console.WriteLine(texto);
            }
        }
    }

    // ── Discos ──────────────────────────────────────────────────────────────────

    static class Discos
    {
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        static extern bool GetVolumeInformation(string raiz, StringBuilder nombre, int tamNombre,
            out uint serie, out uint maxComponente, out uint flags, StringBuilder fs, int tamFs);

        public static string Serie(string raiz)
        {
            uint serie, max, flags;
            if (!GetVolumeInformation(raiz, new StringBuilder(261), 261, out serie, out max, out flags, new StringBuilder(261), 261))
                return null;
            return serie.ToString("X8");
        }

        /// Raíz (p. ej. "E:\") del volumen con esa serie, o null si no está conectado.
        public static string Buscar(string serie)
        {
            if (string.IsNullOrEmpty(serie)) return null;
            foreach (DriveInfo d in DriveInfo.GetDrives())
            {
                if (!d.IsReady) continue;
                if (string.Equals(Serie(d.RootDirectory.FullName), serie, StringComparison.OrdinalIgnoreCase))
                    return d.RootDirectory.FullName;
            }
            return null;
        }

        public static string Describir(DriveInfo d)
        {
            string tipo = d.DriveType == DriveType.Removable ? "extraíble"
                        : d.DriveType == DriveType.Network ? "de red"
                        : d.DriveType == DriveType.Fixed ? "local" : d.DriveType.ToString();
            string etiqueta = string.IsNullOrEmpty(d.VolumeLabel) ? "Sin nombre" : d.VolumeLabel;
            string sistema = d.RootDirectory.FullName.Equals(Path.GetPathRoot(Environment.SystemDirectory),
                StringComparison.OrdinalIgnoreCase) ? "  · disco de Windows" : "";
            return string.Format("{0}  {1} ({2}) — {3} libres de {4}{5}",
                d.Name.TrimEnd('\\'), etiqueta, tipo, Tam(d.AvailableFreeSpace), Tam(d.TotalSize), sistema);
        }

        public static string Tam(long b)
        {
            double v = b; string[] u = { "B", "KB", "MB", "GB", "TB" }; int i = 0;
            while (v >= 1024 && i < u.Length - 1) { v /= 1024; i++; }
            return v.ToString(i == 0 ? "0" : "0.#") + " " + u[i];
        }
    }

    // ── Diálogo de elección de disco ───────────────────────────────────────────

    class ElegirDisco : Form
    {
        readonly ListBox lista = new ListBox();
        readonly List<DriveInfo> discos = new List<DriveInfo>();
        public DriveInfo Elegido;

        public ElegirDisco(string mensaje)
        {
            Text = "Aeria — Descarga de la bodycam";
            FormBorderStyle = FormBorderStyle.FixedDialog;
            MaximizeBox = false; MinimizeBox = false;
            StartPosition = FormStartPosition.CenterScreen;
            TopMost = true;
            ClientSize = new Size(560, 300);
            Font = new Font("Segoe UI", 10f);

            Label titulo = new Label();
            titulo.Text = mensaje;
            titulo.SetBounds(16, 12, 528, 56);

            lista.SetBounds(16, 72, 528, 170);
            lista.IntegralHeight = false;
            lista.DoubleClick += delegate { Aceptar(); };

            Button ok = new Button(); ok.Text = "Guardar aquí"; ok.SetBounds(328, 254, 104, 32);
            ok.Click += delegate { Aceptar(); };
            Button cancelar = new Button(); cancelar.Text = "Ahora no"; cancelar.SetBounds(440, 254, 104, 32);
            cancelar.DialogResult = DialogResult.Cancel;
            Button refrescar = new Button(); refrescar.Text = "Actualizar lista"; refrescar.SetBounds(16, 254, 130, 32);
            refrescar.Click += delegate { Rellenar(); };

            Controls.AddRange(new Control[] { titulo, lista, ok, cancelar, refrescar });
            AcceptButton = ok; CancelButton = cancelar;
            Rellenar();
        }

        void Rellenar()
        {
            lista.Items.Clear(); discos.Clear();
            // Primero los extraíbles: lo normal es un disco duro externo.
            IEnumerable<DriveInfo> listos = DriveInfo.GetDrives().Where(d => d.IsReady &&
                (d.DriveType == DriveType.Fixed || d.DriveType == DriveType.Removable || d.DriveType == DriveType.Network))
                .OrderBy(d => d.DriveType == DriveType.Removable ? 0 : 1).ThenBy(d => d.Name);
            foreach (DriveInfo d in listos)
            {
                try { lista.Items.Add(Discos.Describir(d)); discos.Add(d); } catch { }
            }
            if (lista.Items.Count > 0) lista.SelectedIndex = 0;
        }

        void Aceptar()
        {
            if (lista.SelectedIndex < 0) return;
            Elegido = discos[lista.SelectedIndex];
            DialogResult = DialogResult.OK;
            Close();
        }
    }

    // ── Índice publicado por la unidad ───────────────────────────────────────────

    class Indice
    {
        public int formato;
        public string bwc;
        public long generado_ms;
        public List<Entrada> ficheros = new List<Entrada>();
    }

    class Entrada
    {
        public string ruta;
        public long bytes;
        public string sha256;

        /// Un .fev con su hash y una ruta que no se sale de la carpeta de destino.
        public bool Valida()
        {
            return !string.IsNullOrEmpty(ruta) && bytes > 0 &&
                ruta.EndsWith(".fev", StringComparison.OrdinalIgnoreCase) &&
                ruta.IndexOfAny(new char[] { '\\', ':' }) < 0 &&
                ruta.Split('/').All(p => p != "" && p != "." && p != "..") &&
                sha256 != null && sha256.Length == 64 && sha256.All(Uri.IsHexDigit);
        }

        public long modificado_ms;
    }

    // ── Origen: la carpeta FalconOne vista por el Shell (MTP o carpeta normal) ──

    class Origen
    {
        public readonly dynamic Shell;
        public readonly dynamic FalconOne;   // Shell Folder
        public readonly string Clave;        // identifica la conexión (ruta del aparato)
        public readonly string Nombre;       // nombre del aparato en "Este equipo"

        public Origen(dynamic shell, dynamic falconOne, string clave, string nombre)
        {
            Shell = shell; FalconOne = falconOne; Clave = clave; Nombre = nombre;
        }

        const int SSF_DRIVES = 17;   // "Este equipo"

        /// Busca bodycams conectadas: aparatos portátiles con <almacenamiento>\FalconOne.
        public static List<Origen> Buscar(dynamic shell)
        {
            List<Origen> res = new List<Origen>();
            dynamic equipo = shell.NameSpace(SSF_DRIVES);
            if (equipo == null) return res;
            foreach (dynamic aparato in equipo.Items())
            {
                try
                {
                    // Las letras de unidad son sistema de ficheros; los MTP no.
                    if (aparato.IsFileSystem || !aparato.IsFolder) continue;
                    dynamic carpetaAparato = aparato.GetFolder;
                    if (carpetaAparato == null) continue;
                    foreach (dynamic almacen in carpetaAparato.Items())
                    {
                        if (!almacen.IsFolder) continue;
                        dynamic f1 = Hijo(almacen.GetFolder, "FalconOne");
                        if (f1 == null || !f1.IsFolder) continue;
                        res.Add(new Origen(shell, f1.GetFolder, (string)aparato.Path + "|" + (string)almacen.Name, (string)aparato.Name));
                    }
                }
                catch (Exception e) { Log.Escribir("aparato ilegible: " + e.Message); }
            }
            return res;
        }

        public static Origen DeCarpeta(dynamic shell, string ruta)
        {
            dynamic f = shell.NameSpace(Path.GetFullPath(ruta));
            if (f == null) throw new DirectoryNotFoundException(ruta);
            return new Origen(shell, f, "local|" + ruta, "carpeta " + ruta);
        }

        public static dynamic Hijo(dynamic carpeta, string nombre)
        {
            if (carpeta == null) return null;
            foreach (dynamic it in carpeta.Items())
            {
                if (string.Equals((string)it.Name, nombre, StringComparison.OrdinalIgnoreCase)) return it;
                // Con "ocultar extensiones" el Name no la lleva: comparamos también la ruta.
                string p = (string)it.Path;
                if (p != null && p.EndsWith("\\" + nombre, StringComparison.OrdinalIgnoreCase)) return it;
            }
            return null;
        }

        /// El elemento en "a/b/c.fev" relativo a FalconOne, o null.
        public dynamic Elemento(string ruta)
        {
            string[] partes = ruta.Split('/');
            dynamic carpeta = FalconOne;
            for (int i = 0; i < partes.Length; i++)
            {
                dynamic it = Hijo(carpeta, partes[i]);
                if (it == null) return null;
                if (i == partes.Length - 1) return it;
                if (!it.IsFolder) return null;
                carpeta = it.GetFolder;
            }
            return null;
        }

        // CopyHere: 4 sin progreso, 16 sí a todo, 512 sin confirmar carpetas, 1024 sin UI de error.
        const int FLAGS_COPIA = 4 | 16 | 512 | 1024;

        /// Copia el elemento a la carpeta local y espera a que esté entero. CopyHere es
        /// asíncrono y no avisa al terminar: se espera a que el tamaño llegue y se quede quieto.
        public string CopiarA(dynamic elemento, string carpetaLocal, string nombre, long bytesEsperados)
        {
            string destino = Path.Combine(carpetaLocal, nombre);
            if (File.Exists(destino)) File.Delete(destino);
            dynamic carpeta = Shell.NameSpace(carpetaLocal);
            carpeta.CopyHere(elemento, FLAGS_COPIA);

            // Margen: 1 MB/s como mínimo, más un minuto.
            DateTime limite = DateTime.Now.AddSeconds(60 + Math.Max(bytesEsperados, 0) / (1024 * 1024));
            long ultimo = -1; int quieto = 0;
            while (DateTime.Now < limite)
            {
                Thread.Sleep(500);
                if (!File.Exists(destino)) continue;
                long t;
                try { t = new FileInfo(destino).Length; } catch { continue; }
                if (t == ultimo) quieto++; else { quieto = 0; ultimo = t; }
                bool completo = bytesEsperados >= 0 ? t == bytesEsperados : t > 0;
                if (completo && quieto >= 2 && SePuedeAbrir(destino)) return destino;
            }
            throw new TimeoutException("la copia de " + nombre + " no terminó (" + ultimo + " de " + bytesEsperados + " B)");
        }

        static bool SePuedeAbrir(string ruta)
        {
            try { using (File.Open(ruta, FileMode.Open, FileAccess.Read, FileShare.None)) return true; }
            catch { return false; }
        }
    }

    // ── El motor: detectar, elegir destino, copiar y verificar ─────────────────

    class Motor
    {
        Config config;
        readonly Opciones op;
        readonly Bandeja bandeja;   // null en modo --una-vez
        readonly HashSet<string> atendidos = new HashSet<string>();
        readonly Dictionary<string, DateTime> vistoDesde = new Dictionary<string, DateTime>();

        public volatile bool Forzar;

        public Motor(Config c, Opciones o, Bandeja b) { config = c; op = o; bandeja = b; }

        public void CambiarConfig(Config c) { config = c; }

        void Estado(string s) { Log.Escribir(s); if (bandeja != null) bandeja.Estado(s); }
        void Aviso(string t, string s, bool error) { Log.Escribir(t + ": " + s); if (bandeja != null) bandeja.Aviso(t, s, error); }

        /// Un pase de detección. Se llama desde el hilo STA del motor.
        public bool Pase(dynamic shell)
        {
            List<Origen> origenes = op.Origen != null
                ? new List<Origen> { Origen.DeCarpeta(shell, op.Origen) }
                : Origen.Buscar(shell);

            // Lo que ya no está se olvida: al volver a enchufarla se descarga otra vez.
            HashSet<string> presentes = new HashSet<string>(origenes.Select(o => o.Clave));
            atendidos.RemoveWhere(k => !presentes.Contains(k));
            foreach (string k in vistoDesde.Keys.ToList()) if (!presentes.Contains(k)) vistoDesde.Remove(k);

            bool forzar = Forzar; Forzar = false;
            bool todoBien = true;
            foreach (Origen o in origenes)
            {
                if (!vistoDesde.ContainsKey(o.Clave)) vistoDesde[o.Clave] = DateTime.UtcNow;
                if (atendidos.Contains(o.Clave) && !forzar) continue;
                bool? r = Descargar(o, vistoDesde[o.Clave]);
                if (r == null) continue;          // índice aún no listo: se reintenta en el siguiente pase
                atendidos.Add(o.Clave);
                todoBien &= r.Value;
            }
            if (origenes.Count == 0) Estado("Esperando una bodycam");
            return todoBien;
        }

        public bool PaseUnico()
        {
            dynamic shell = Activator.CreateInstance(Type.GetTypeFromProgID("Shell.Application"));
            if (op.Origen != null) vistoDesde["local|" + op.Origen] = DateTime.UtcNow.AddHours(-1);
            return Pase(shell);
        }

        /// Raíz de destino, preguntando si hace falta. Null si el usuario no elige.
        string RaizDestino()
        {
            if (op.Destino != null) return op.Destino;
            string raiz = Discos.Buscar(config.VolumenSerie);
            if (raiz != null) return Path.Combine(raiz, config.Carpeta);
            if (bandeja == null) return null;

            string mensaje = config.VolumenSerie == null
                ? "¿Dónde quieres que se guarden los archivos al conectar la bodycam?\nSe usará este disco a partir de ahora."
                : "No se encuentra el disco «" + config.VolumenNombre + "», donde se guardaban los archivos.\nConéctalo, o elige otro disco.";
            Config nueva = bandeja.PreguntarDisco(mensaje, config);
            if (nueva == null) return null;
            config = nueva;
            return RaizDestino();
        }

        /// true = todo copiado y verificado; false = algún fallo; null = reintentar luego.
        bool? Descargar(Origen o, DateTime vistoUtc)
        {
            Indice indice = LeerIndice(o);
            long vistoMs = (long)(vistoUtc - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalMilliseconds;
            // La unidad rehace el índice al enchufarla. Hasta 45 s se espera al nuevo;
            // después vale el que haya, si es válido: cada copia se comprueba con su hash.
            bool fresco = indice != null && indice.generado_ms >= vistoMs - 120000;
            if (!fresco && (DateTime.UtcNow - vistoUtc).TotalSeconds < 45 && op.Origen == null)
            {
                Estado(o.Nombre + ": esperando a que la bodycam prepare la lista…");
                return null;
            }

            if (indice == null)
            {
                Aviso(o.Nombre, "La bodycam no tiene una lista válida: no se ha copiado nada. " +
                    "Vuelve a conectarla o actualiza su aplicación.", true);
                return false;
            }
            string bwc = !string.IsNullOrEmpty(indice.bwc) ? indice.bwc : "BWC-desconocida";
            List<Entrada> entradas = indice.ficheros;

            string raiz = RaizDestino();
            if (raiz == null)
            {
                Aviso(bwc + " conectada", "No hay disco de destino: no se ha descargado nada.", true);
                return false;
            }
            string carpetaUnidad = Path.Combine(raiz, Limpiar(bwc));
            string parcial = Path.Combine(raiz, ".parcial");
            Directory.CreateDirectory(carpetaUnidad);
            Directory.CreateDirectory(parcial);
            Registro registro = new Registro(Path.Combine(raiz, "registro_descargas.csv"));

            int copiados = 0, yaEstaban = 0, fallos = 0;
            Estado(bwc + ": " + entradas.Count + " archivos → " + carpetaUnidad);
            for (int i = 0; i < entradas.Count; i++)
            {
                Entrada e = entradas[i];
                string final = Path.Combine(carpetaUnidad, e.ruta.Replace('/', '\\'));
                try
                {
                    if (File.Exists(final) && new FileInfo(final).Length == e.bytes &&
                        registro.Verificado(bwc, e.ruta, e.sha256))
                    {
                        yaEstaban++;
                        continue;
                    }
                    if (bandeja != null) bandeja.Estado(bwc + ": copiando " + (i + 1) + " de " + entradas.Count);
                    dynamic it = o.Elemento(e.ruta);
                    if (it == null) throw new FileNotFoundException("ya no está en la bodycam");

                    string nombre = e.ruta.Substring(e.ruta.LastIndexOf('/') + 1);
                    string tmp = o.CopiarA(it, parcial, nombre, e.bytes);
                    string sha = Sha256(tmp);
                    if (!sha.Equals(e.sha256, StringComparison.OrdinalIgnoreCase))
                    {
                        File.Delete(tmp);
                        throw new IOException("el SHA-256 de la copia no coincide con el de la bodycam");
                    }
                    Directory.CreateDirectory(Path.GetDirectoryName(final));
                    if (File.Exists(final))
                    {
                        // Solo pasa con manifest.json.fev, que la unidad recifra al cambiar el
                        // manifest. La versión anterior no se pierde: se guarda con su hash.
                        string viejo = final + "." + Sha256(final).Substring(0, 12) + ".anterior";
                        if (!File.Exists(viejo)) File.Move(final, viejo); else File.Delete(final);
                    }
                    File.Move(tmp, final);
                    registro.Apuntar(bwc, e.ruta, new FileInfo(final).Length, sha, "verificado");
                    copiados++;
                }
                catch (Exception ex)
                {
                    fallos++;
                    registro.Apuntar(bwc, e.ruta, e.bytes, e.sha256 ?? "", "ERROR: " + ex.Message);
                    Log.Escribir(bwc + " " + e.ruta + ": " + ex.Message);
                }
            }

            string resumen = copiados + " copiados, " + yaEstaban + " ya estaban" +
                (fallos > 0 ? ", " + fallos + " con error (vuelve a conectarla)" : "");
            Aviso(bwc + (fallos > 0 ? ": descarga incompleta" : ": descarga terminada"), resumen + "\n" + carpetaUnidad, fallos > 0);
            Estado(bwc + ": " + resumen);
            return fallos == 0;
        }

        Indice LeerIndice(Origen o)
        {
            try
            {
                dynamic it = Origen.Hijo(o.FalconOne, "descarga_pc.json");
                if (it == null) return null;
                string tmpDir = Path.Combine(Path.GetTempPath(), "AeriaDescarga");
                Directory.CreateDirectory(tmpDir);
                string f = o.CopiarA(it, tmpDir, "descarga_pc.json", -1);
                string texto = File.ReadAllText(f, Encoding.UTF8);
                File.Delete(f);
                Indice ind = new JavaScriptSerializer().Deserialize<Indice>(texto);
                if (ind == null || ind.formato != 2) { Log.Escribir("índice de formato desconocido"); return null; }
                if (ind.ficheros == null || !ind.ficheros.All(e => e != null && e.Valida()))
                {
                    Log.Escribir("índice con entradas no válidas");
                    return null;
                }
                return ind;
            }
            catch (Exception e) { Log.Escribir("no se pudo leer el índice: " + e.Message); return null; }
        }

        static string Limpiar(string s)
        {
            foreach (char c in Path.GetInvalidFileNameChars()) s = s.Replace(c, '_');
            return s;
        }

        public static string Sha256(string ruta)
        {
            using (SHA256 h = SHA256.Create())
            using (FileStream f = File.OpenRead(ruta))
                return BitConverter.ToString(h.ComputeHash(f)).Replace("-", "").ToLowerInvariant();
        }
    }

    /// registro_descargas.csv: la cadena de custodia de lo que pasó por este PC.
    class Registro
    {
        readonly string ruta;
        readonly HashSet<string> verificados = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

        public Registro(string ruta)
        {
            this.ruta = ruta;
            if (!File.Exists(ruta))
                File.WriteAllText(ruta, "fecha_utc;equipo;usuario;bwc;ruta;bytes;sha256;resultado" + Environment.NewLine, Encoding.UTF8);
            foreach (string l in File.ReadAllLines(ruta, Encoding.UTF8))
            {
                string[] c = l.Split(';');
                if (c.Length >= 8 && c[7] == "verificado") verificados.Add(c[3] + "|" + c[4] + "|" + c[6]);
            }
        }

        public bool Verificado(string bwc, string r, string sha) { return verificados.Contains(bwc + "|" + r + "|" + sha); }

        public void Apuntar(string bwc, string r, long bytes, string sha, string resultado)
        {
            string linea = string.Join(";", new string[] {
                DateTime.UtcNow.ToString("yyyy-MM-ddTHH:mm:ssZ"), Environment.MachineName, Environment.UserName,
                bwc, r, bytes.ToString(), sha, resultado.Replace(';', ',').Replace('\n', ' ') });
            File.AppendAllText(ruta, linea + Environment.NewLine, Encoding.UTF8);
            if (resultado == "verificado") verificados.Add(bwc + "|" + r + "|" + sha);
        }
    }

    // ── Bandeja del sistema ─────────────────────────────────────────────────────

    class Bandeja : ApplicationContext
    {
        const string CLAVE_RUN = @"Software\Microsoft\Windows\CurrentVersion\Run";
        const string NOMBRE_RUN = "AeriaDescarga";

        readonly NotifyIcon icono = new NotifyIcon();
        readonly ToolStripMenuItem estado = new ToolStripMenuItem("Iniciando…");
        readonly ToolStripMenuItem destino = new ToolStripMenuItem();
        readonly ToolStripMenuItem autoarranque = new ToolStripMenuItem("Iniciar con Windows");
        readonly Control ui = new Control();   // para volver al hilo de la interfaz
        readonly Motor motor;
        readonly Icon iconoReposo, iconoTrabajando;
        volatile bool salir;

        public Bandeja(Opciones op)
        {
            ui.CreateControl();
            iconoReposo = Dibujar(Color.FromArgb(32, 90, 160));
            iconoTrabajando = Dibujar(Color.FromArgb(214, 120, 20));

            motor = new Motor(Config.Cargar(), op, this);

            estado.Enabled = false;
            ContextMenuStrip menu = new ContextMenuStrip();
            menu.Items.Add(estado);
            menu.Items.Add(destino);
            destino.Enabled = false;
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add("Descargar ahora", null, delegate { motor.Forzar = true; });
            menu.Items.Add("Cambiar disco de destino…", null, delegate { CambiarDisco(); });
            menu.Items.Add("Abrir carpeta de destino", null, delegate { AbrirDestino(); });
            autoarranque.Checked = Autoarranque();
            autoarranque.Click += delegate { Autoarranque(!autoarranque.Checked); autoarranque.Checked = Autoarranque(); };
            menu.Items.Add(autoarranque);
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add("Salir", null, delegate { salir = true; icono.Visible = false; ExitThread(); });

            icono.Icon = iconoReposo;
            icono.Text = "Aeria — Descarga de la bodycam";
            icono.ContextMenuStrip = menu;
            icono.DoubleClick += delegate { AbrirDestino(); };
            icono.Visible = true;
            PintarDestino(Config.Cargar());

            // La primera vez que se instala se pone en el arranque de Windows: si no, al
            // reiniciar el PC nadie descarga. Se puede quitar desde el menú.
            if (!File.Exists(Path.Combine(Config.Dir, "config.json"))) { Autoarranque(true); autoarranque.Checked = Autoarranque(); }

            // El Shell (y MTP) va en un hilo STA propio, para no congelar el menú.
            Thread t = new Thread(Bucle);
            t.IsBackground = true;
            t.SetApartmentState(ApartmentState.STA);
            t.Start();
        }

        void Bucle()
        {
            dynamic shell = Activator.CreateInstance(Type.GetTypeFromProgID("Shell.Application"));
            while (!salir)
            {
                try { motor.Pase(shell); }
                catch (Exception e) { Log.Escribir("pase fallido: " + e); }
                Trabajando(false);
                for (int i = 0; i < 8 && !salir && !motor.Forzar; i++) Thread.Sleep(500);
            }
        }

        void EnUi(MethodInvoker m) { if (salir) return; try { ui.Invoke(m); } catch { } }

        public void Estado(string s)
        {
            bool trabajando = s.Contains("copiando") || s.Contains("esperando a que");
            EnUi(delegate
            {
                estado.Text = s.Length > 120 ? s.Substring(0, 117) + "…" : s;
                icono.Text = (s.Length > 60 ? s.Substring(0, 60) : s);
                icono.Icon = trabajando ? iconoTrabajando : iconoReposo;
            });
        }

        void Trabajando(bool si) { EnUi(delegate { icono.Icon = si ? iconoTrabajando : iconoReposo; }); }

        public void Aviso(string titulo, string texto, bool error)
        {
            EnUi(delegate { icono.ShowBalloonTip(8000, titulo, texto, error ? ToolTipIcon.Warning : ToolTipIcon.Info); });
        }

        /// Se llama desde el hilo del motor; enseña el diálogo en el de la interfaz.
        public Config PreguntarDisco(string mensaje, Config actual)
        {
            Config res = null;
            EnUi(delegate
            {
                using (ElegirDisco d = new ElegirDisco(mensaje))
                {
                    if (d.ShowDialog() != DialogResult.OK || d.Elegido == null) return;
                    Config c = new Config();
                    c.Carpeta = actual.Carpeta;
                    c.VolumenSerie = Discos.Serie(d.Elegido.RootDirectory.FullName);
                    c.VolumenNombre = Discos.Describir(d.Elegido).Split('—')[0].Trim();
                    if (c.VolumenSerie == null) { MessageBox.Show("No se puede leer ese disco."); return; }
                    c.Guardar();
                    PintarDestino(c);
                    res = c;
                }
            });
            if (res != null) Log.Escribir("destino: " + res.VolumenNombre + " (serie " + res.VolumenSerie + ")");
            return res;
        }

        void CambiarDisco()
        {
            Config actual = Config.Cargar();
            using (ElegirDisco d = new ElegirDisco("¿Dónde quieres que se guarden los archivos al conectar la bodycam?" +
                (actual.VolumenNombre != null ? "\nAhora: " + actual.VolumenNombre : "")))
            {
                if (d.ShowDialog() != DialogResult.OK || d.Elegido == null) return;
                Config c = new Config();
                c.Carpeta = actual.Carpeta;
                c.VolumenSerie = Discos.Serie(d.Elegido.RootDirectory.FullName);
                c.VolumenNombre = Discos.Describir(d.Elegido).Split('—')[0].Trim();
                if (c.VolumenSerie == null) { MessageBox.Show("No se puede leer ese disco."); return; }
                c.Guardar();
                motor.CambiarConfig(c);
                PintarDestino(c);
                Log.Escribir("destino cambiado a mano: " + c.VolumenNombre + " (serie " + c.VolumenSerie + ")");
            }
        }

        void PintarDestino(Config c)
        {
            destino.Text = c.VolumenSerie == null ? "Destino: sin elegir (se preguntará)" : "Destino: " + c.VolumenNombre + "\\" + c.Carpeta;
        }

        void AbrirDestino()
        {
            Config c = Config.Cargar();
            string raiz = Discos.Buscar(c.VolumenSerie);
            if (raiz == null) { MessageBox.Show("El disco de destino no está conectado."); return; }
            string dir = Path.Combine(raiz, c.Carpeta);
            Directory.CreateDirectory(dir);
            System.Diagnostics.Process.Start("explorer.exe", "\"" + dir + "\"");
        }

        static bool Autoarranque()
        {
            using (RegistryKey k = Registry.CurrentUser.OpenSubKey(CLAVE_RUN))
                return k != null && k.GetValue(NOMBRE_RUN) != null;
        }

        static void Autoarranque(bool si)
        {
            using (RegistryKey k = Registry.CurrentUser.CreateSubKey(CLAVE_RUN))
            {
                if (si) k.SetValue(NOMBRE_RUN, "\"" + Application.ExecutablePath + "\"");
                else if (k.GetValue(NOMBRE_RUN) != null) k.DeleteValue(NOMBRE_RUN);
            }
        }

        static Icon Dibujar(Color fondo)
        {
            using (Bitmap b = new Bitmap(32, 32))
            {
                using (Graphics g = Graphics.FromImage(b))
                using (SolidBrush br = new SolidBrush(fondo))
                using (Font f = new Font("Segoe UI", 13f, FontStyle.Bold, GraphicsUnit.Pixel))
                {
                    g.SmoothingMode = System.Drawing.Drawing2D.SmoothingMode.AntiAlias;
                    g.FillEllipse(br, 1, 1, 30, 30);
                    StringFormat sf = new StringFormat(); sf.Alignment = StringAlignment.Center; sf.LineAlignment = StringAlignment.Center;
                    g.DrawString("BC", f, Brushes.White, new RectangleF(0, 0, 32, 32), sf);
                }
                return Icon.FromHandle(b.GetHicon());
            }
        }
    }
}
