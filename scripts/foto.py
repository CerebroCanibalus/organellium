import sys, subprocess, os
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MODES = {
    'canal': 'foto_canal_perfil.py',
    'diff': 'foto_diff_mapa.py',
    'radio': 'foto_radio.py',
    'region': 'foto_region.py',
    'tabla': 'foto_tabla.py',
    'veredicto': 'foto_veredicto.py',
}
def main():
    if len(sys.argv) < 2 or sys.argv[1] not in MODES:
        print("Uso: python foto.py <modo> [args...]")
        print("Modos:", ", ".join(MODES))
        sys.exit(1)
    mode = sys.argv[1]
    script = os.path.join(ROOT, 'scripts', MODES[mode])
    subprocess.run([sys.executable, script] + sys.argv[2:])
if __name__ == '__main__':
    main()
