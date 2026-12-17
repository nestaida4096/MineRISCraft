$ErrorActionPreference = 'Stop'
$root = (Get-Location).ProviderPath
$cppPath = Join-Path $root 'native\src\rv64_dbt.cpp'
$testPath = Join-Path $root 'native\tests\rv64_dbt_tests.cpp'

if (-not (Test-Path -LiteralPath $cppPath) -or -not (Test-Path -LiteralPath $testPath)) {
    throw 'Expected source files were not found. Run this script from the repository root.'
}
$tracked = git -C $root status --porcelain --untracked-files=no
if ($LASTEXITCODE -ne 0) { throw 'Could not inspect Git status.' }
if ($tracked) { throw "Tracked files are already modified; refusing to overwrite them:`n$tracked" }

function Replace-Unique([string]$Text, [string]$Old, [string]$New, [string]$Label) {
    $count = 0
    $offset = 0
    while (($found = $Text.IndexOf($Old, $offset, [StringComparison]::Ordinal)) -ge 0) {
        $count++
        $offset = $found + $Old.Length
    }
    if ($count -ne 1) { throw "Expected exactly one match for '$Label'; found $count. No files have been written." }
    return $Text.Replace($Old, $New)
}

$cppOriginal = [IO.File]::ReadAllText($cppPath)
$testOriginal = [IO.File]::ReadAllText($testPath)
$cppNl = if ($cppOriginal.Contains("`r`n")) { "`r`n" } else { "`n" }
$testNl = if ($testOriginal.Contains("`r`n")) { "`r`n" } else { "`n" }
$cpp = $cppOriginal.Replace("`r`n", "`n")
$test = $testOriginal.Replace("`r`n", "`n")

$cpp = Replace-Unique $cpp @'
    Block decode(const CpuState& state) const {
        Block block;
        auto pc = state.pc;
'@ @'
    Block decode_at(const CpuState& state, std::uint64_t start_pc) const {
        Block block;
        auto pc = start_pc;
'@ 'decode entry point'

$cpp = Replace-Unique $cpp '        block.byte_size=pc-state.pc;' '        block.byte_size=pc-start_pc;' 'decoded block byte size base'
$cpp = Replace-Unique $cpp '    void rebuild_region(std::uint64_t entry_pc, bool scheduler_block) {' '    void rebuild_region(const CpuState& state, std::uint64_t entry_pc, bool scheduler_block) {' 'region builder signature'

$cpp = Replace-Unique $cpp @'
            const auto guest_pc = pending.front();
            pending.pop_front();
            const auto found = cache.find(guest_pc);
            if (found == cache.end() || !selected_blocks.insert(guest_pc).second) {
                continue;
            }
            const auto& decoded = found->second;
'@ @'
            const auto guest_pc = pending.front();
            pending.pop_front();
            if (!selected_blocks.insert(guest_pc).second) {
                continue;
            }
            auto found = cache.find(guest_pc);
            if (found == cache.end()) {
                // Decode reachable successors during region construction so ordinary
                // control flow does not require a separate LLVM compilation per block.
                // Scheduler mode still selects only its current block (limit = 1).
                found = cache.emplace(guest_pc, decode_at(state, guest_pc)).first;
            }
            const auto& decoded = found->second;
'@ 'decode reachable region successors'

$cpp = Replace-Unique $cpp '                auto decoded = impl_->decode(state);' '                auto decoded = impl_->decode_at(state, state.pc);' 'run_internal decode call'
$cpp = Replace-Unique $cpp '            impl_->rebuild_region(state.pc, scheduler_block);' '            impl_->rebuild_region(state, state.pc, scheduler_block);' 'run_internal region builder call'

$test = Replace-Unique $test @'
    require(dbt.run_scheduler_block(s,256)==2&&s.retired==2,
            "scheduler mode retires operation and terminating branch as one block");
'@ @'
    require(dbt.run_scheduler_block(s,256)==2&&s.retired==2,
            "scheduler mode retires operation and terminating branch as one block");
    require(dbt.cached_blocks()==1,
            "scheduler mode does not predecode successor blocks");
'@ 'scheduler mode decode-ahead guard'

$test = Replace-Unique $test @'
    require(dbt.run(s,3)==3&&s.retired==3,"conditional branch retired count");
    require(s.pc==base+16&&s.x[3]==0&&s.x[0]==0,"conditional branch target and skipped instruction");
'@ @'
    require(dbt.run(s,3)==3&&s.retired==3,"conditional branch retired count");
    require(s.pc==base+16&&s.x[3]==0&&s.x[0]==0,"conditional branch target and skipped instruction");

    // Region construction decodes both conditional successors and direct JAL targets.
    dbt.invalidate_all();
    std::fill(ram.begin(),ram.end(),0);
    emit(ram,0,enc_b(8,2,1,0));       // BEQ x1,x2,+8 -> base+8
    emit(ram,4,0x00c0006fU);          // JAL x0,+12 -> base+16
    emit(ram,8,0x0080006fU);          // JAL x0,+8 -> base+16
    emit(ram,16,0xff1ff06fU);         // JAL x0,-16 -> base
    s={};s.ram=ram.data();s.ram_base=base;s.ram_size=ram.size();s.pc=base;
    s.x[1]=1;s.x[2]=1;
    require(dbt.run(s,1)==1&&s.pc==base+8,
            "decode-ahead branch taken path executes");
    require(dbt.cached_blocks()==4,
            "decode-ahead caches branch, fallthrough, and direct jump target blocks");
    const auto predecoded_region_builds=dbt.region_build_count();
    s.pc=base;s.retired=0;s.x[1]=0;s.x[2]=1;
    require(dbt.run(s,1)==1&&s.pc==base+4,
            "decode-ahead branch not-taken path executes");
    require(dbt.run(s,1)==1&&s.pc==base+16,
            "decode-ahead fallthrough direct JAL executes");
    require(dbt.run(s,1)==1&&s.pc==base,
            "decode-ahead direct JAL target returns to entry");
    require(dbt.region_build_count()==predecoded_region_builds,
            "predecoded branch and direct JAL paths reuse the compiled region");
'@ 'conditional and direct JAL decode-ahead regression'

# Prepare both complete files in memory before writing either one.
$cppOutput = $cpp.Replace("`n", $cppNl)
$testOutput = $test.Replace("`n", $testNl)

[IO.File]::WriteAllText($cppPath, $cppOutput, [Text.UTF8Encoding]::new($false))
[IO.File]::WriteAllText($testPath, $testOutput, [Text.UTF8Encoding]::new($false))

Write-Host 'Decode-ahead source and regression-test edits applied.'
git -C $root diff --check
if ($LASTEXITCODE -ne 0) { throw 'git diff --check failed; inspect the working tree.' }
git -C $root diff --stat
Write-Host "`nReview the complete diff with: git -C `"$root`" diff -- native/src/rv64_dbt.cpp native/tests/rv64_dbt_tests.cpp"
