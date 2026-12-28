# Scripts Index (unified entry points)

## Core (no tocar)
- organellium.bat / organellium.ps1 - entrada principal (build/test/run)
- master-test.bat (raiz) - suites de test
- check_mixins.ps1 - huerfanos de mixins
- erify_docs.ps1 / erificar_docs_publicas.ps1 - gates de docs
- gen_modules.py / gen_lang_es.py - generadores
- scripts/lib/opciones_juego.ps1 - sync de opciones (compartido)

## A/B benchmarks
- b.ps1 -Baseline {sodium|vectors} -Tag <t> -Sec 12 -View 12 - A/B unificado
  - sodium: Organellium vs Sodium (vanilla-baseline)
  - vectors: Organellium vs Vectors (vectors-baseline)
- organellium_ab.py - A/B generico con pregen (legacy, mantener por ahora)

## Capturas
- screenshot.ps1 -Name X -Daytime 6000 -View N -Wait 400 -Shots 1 -Cam "x y z yaw pitch" - captura generica
- light_shot.ps1, lod_shot.ps1, 	errain_shot.ps1, entity_shadow_shot.ps1, coral_visual_shot.ps1 - capturas especificas (legacy)

## Luz
- luz_captura.ps1 - captura de luz (monolito)
- luz_check.ps1, luz_perfil.py, luz_halo.py, luz_latencia.py, luz_visual.py - analisis de luz
- luz_stability.ps1, luz_stress.ps1 - estabilidad/estres de luz

## JFR / Profiling
- jfr_profile.ps1 - entry point
- jfr_alloc.py, jfr_cpu.py, jfr_hilos.py, jfr_light_frames.py, jfr_pilas.py - analisis JFR

## Cache
- cache_dump.py, cache_hit.py, cache_por_secY.py, cache_revisita.py, cache_tile.py

## Fotos (analisis visual)
- oto_canal_perfil.py, oto_diff_mapa.py, oto_radio.py, oto_region.py, oto_tabla.py, oto_veredicto.py

## Verificadores visuales
- dia_check.py, mob_check.py, particula_check.py, estres_check.py, planicie_check.py, eemplazo_check.py

## One-offs / auditoria (movidos a _privado/scripts/)
- audit_*, fix_*, rebrand_*, move_packages, folder_merge_plan, extract_mc_sources, etc.

## Obsoletos (borrados)
- light_stability.ps1 (dup de luz_stability.ps1)
- light_stress.ps1 (dup de luz_stress.ps1)
- cliente_banco.ps1 (dup de cliente_prueba.ps1)
- ab_niebla.bat, ab_paisaje.bat, d1_lod.bat, g3_*, niebla_*, teleport_*, sync_dedicado.bat, find_cauce_logs.bat, medir_draw_cpu.bat (one-offs cerrados)
