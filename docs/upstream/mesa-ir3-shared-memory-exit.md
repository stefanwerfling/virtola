# ir3: a compute shader with too much shared memory ends the process (exit(1))

## Summary

A compute shader that declares more shared memory than the GPU has makes
ir3 end the whole process. On an Adreno 740 (`cs_shared_mem_size` 32 KiB,
reported as `maxComputeSharedMemorySize`), a shader with 48 KiB of
`Workgroup` storage gets to `ir3_get_reg_independent_max_waves()`. That
function logs

    MESA: error: Compute shader (...) which has workgroup barrier cannot be used because it's impossible to have enough concurrent waves.

and calls `exit(1)`. It does this inside `vkCreateComputePipelines`, or
inside whatever thread builds the pipeline. The application gets no error
and has no chance to fall back. (Shaders without a barrier are not
checked there at all.)

Such a shader is invalid usage (VUID-RuntimeSpirv-Workgroup-06530), so the
driver need not make it work. But apps that translate another GPU's
shaders do send them. Console emulators are an example: their guest GPU
has more shared memory, and they cannot always know the size before they
translate. To them a returned error is usable, and a process exit is not.

## Environment

- Samsung Galaxy S23 (SM-S918B), Adreno 740 v2 (chip id 0x43050a01), KGSL.
- Turnip 26.1.6 in a Debian arm64 userland (proot container in an Android
  app; GPU access is plain `/dev/kgsl-3d0`).
- Found with a Switch emulator: one game's compute shader (64x1x1
  workgroup, with a barrier) declares 48 KiB of shared memory. Not yet
  reduced to a standalone test. The expected minimal case is a compute
  shader with `shared uint s[12288];` (48 KiB) on any device whose
  `cs_shared_mem_size` is 32 KiB.

## Change

In `emit_instructions()` (`ir3_compiler_nir.c`), right after
`so->shared_size` is set, a compute shader whose `shared_size` exceeds
`compiler->info->cs_shared_mem_size` is logged and fails the compile
(`ctx->error = true`). `ir3_shader_create_variant()` then returns NULL.
`tu_shader_create()` did not check for that and would dereference the
missing variant. It now frees what it made and returns `VK_ERROR_UNKNOWN`.

The patch we carry is `native/turnip/ir3-shared-limit.patch` (+25 lines).
The `exit(1)` in `ir3_get_reg_independent_max_waves()` stays as it is; the
oversized case just no longer reaches it.

## Result

With the change, the emulator's log shows

    MESA: error: Compute shader ((null)) uses 49152 bytes of shared memory, more than the 32768 a workgroup can have.
    MESA: error: compile failed! ((null):(null))
    Driver rejected compute shader 5F7463314FDBFC35: VK_ERROR_UNKNOWN

and the game keeps running: 4 of 4 starts, against every second start
ending in exit(1) before. The emulator skips dispatches of that pipeline.

## Open questions for upstream

- Is `VK_ERROR_UNKNOWN` the right code? We found none in the spec that
  fits an invalid shader better.
- Freedreno's Gallium driver uses the same compiler; we have not checked
  whether it rejects such shaders earlier.
