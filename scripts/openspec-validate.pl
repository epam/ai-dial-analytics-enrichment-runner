#!/usr/bin/env perl
# Strict OpenSpec validation minus the requirement-length warning (rule: openspec/config.yaml, rules.specs).
#   perl scripts/openspec-validate.pl <change>    validate one change
#   perl scripts/openspec-validate.pl --specs     validate every main spec (any `openspec validate` scope works)
# Runs `openspec validate <args> --strict --json` and fails on every ERROR or WARNING except the
# >500-character requirement warning, which the specs' house style exceeds by design.
# Prints item: [level] path: message for each finding. Exit 0 = clean, 1 = findings, 2 = error.
use strict;
use warnings;
use JSON::PP;
$SIG{__DIE__} = sub { print STDERR $_[0]; exit 2 };

my $LENGTH = qr/Requirement text is very long \(>\d+ characters\)/;

@ARGV or die "usage: perl scripts/openspec-validate.pl <change>|--specs|--all\n";
local $ENV{OPENSPEC_TELEMETRY} = '0';
open(my $out, '-|', 'openspec', 'validate', @ARGV, '--strict', '--json') or die "cannot run openspec: $!\n";
my $json = do { local $/; <$out> };
close($out);    # a failing validation exits non-zero; the report, not the exit code, decides here

my $report = eval { decode_json($json) } or die "openspec validate printed no JSON report:\n$json\n";
if (my $status = $report->{status}) {
    die join('', map { "openspec: $_->{message}\n" } @$status);
}
my $items = $report->{items} or die "openspec validate report has no items:\n$json\n";
@$items or die "openspec validate found nothing to validate for: @ARGV\n";

my ($findings, $ignored) = (0, 0);
for my $item (@$items) {
    for my $issue (@{ $item->{issues} }) {
        next if $issue->{level} eq 'INFO';
        if ($issue->{level} eq 'WARNING' && $issue->{message} =~ $LENGTH) {
            $ignored++;
            next;
        }
        $findings++;
        print "$item->{type}/$item->{id}: [$issue->{level}] $issue->{path}: $issue->{message}\n";
    }
}
printf "%d item(s) validated, %d finding(s); %d requirement-length warning(s) ignored\n",
    scalar(@$items), $findings, $ignored;
exit($findings ? 1 : 0);
