#!/opt/homebrew/bin/nu
# test.nu — the gate for the repo's Nushell scripts: nu-check every module
# under scripts/ and run every scripts/tests/*.nu. Same shape as
# ~/Scripts/test.nu and nushell-fp's gate; offenders are reported by name.
#
#   nu scripts/test.nu
#
# aliases: strict

type SelfPath = path
type RootPath = path
type ScriptPath = string
type ScriptPaths = list<ScriptPath>
type Text = string
type ShellRun = record<exit_code: int, stdout: Text, stderr: Text>
type FailureText = string
type Failures = list<FailureText>

const SELF: SelfPath = (path self)

def main []: nothing -> nothing {
    let root: RootPath = ($SELF | path dirname)
    let scripts: ScriptPaths = (glob ($root | path join '*.nu') | sort | where {|f| ($f | path basename) != 'test.nu'})
    let modules: ScriptPaths = (glob ($root | path join 'lib/*.nu') | sort)
    let tests: ScriptPaths = (glob ($root | path join 'tests/*.nu') | sort)

    let bad_modules: ScriptPaths = (($scripts | append $modules) | where {|m| not (nu-check $m)})
    if not ($bad_modules | is-empty) {
        error make {msg: ("nu-check failed: " + ($bad_modules | str join ", "))}
    }

    let failures: ScriptPaths = ($tests | each {|script|
        let run: ShellRun = (nu $script | complete)
        if $run.exit_code == 0 {
            print ($run.stdout | str trim)
            null
        } else {
            print ($run.stderr | str trim)
            $script
        }
    } | where {|s| $s != null})

    if ($failures | is-empty) {
        print $"ALL GREEN — ($tests | length) test scripts, ($modules | length) lib modules, ($scripts | length) scripts"
    } else {
        error make {msg: ("failing test scripts: " + ($failures | str join ", "))}
    }
}
