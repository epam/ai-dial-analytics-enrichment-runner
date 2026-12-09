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

my $LENGTH = qr/Requirement text is very long \(>\d+ characters\)/;

sub fail { print STDERR @_; exit 2 }

@ARGV or fail("usage: perl scripts/openspec-validate.pl <change>|--specs|--all\n");
local $ENV{OPENSPEC_TELEMETRY} = '0';
open(my $out, '-|', 'openspec', 'validate', @ARGV, '--strict', '--json') or fail("cannot run openspec: $!\n");
my $json = do { local $/; <$out> };
close($out);    # a failing validation exits non-zero; the report, not the exit code, decides here

my $report = eval { decode_json($json) };
ref $report eq 'HASH' or fail("openspec validate printed no JSON report:\n$json\n");
# `status` carries command-level problems, such as an unknown item name; only errors stop the run.
my @errors = grep { ($_->{severity} // 'error') eq 'error' } @{ $report->{status} // [] };
@errors and fail(map { "openspec: $_->{message}\n" } @errors);
my $items = $report->{items} or fail("openspec validate report has no items:\n$json\n");

my ($findings, $ignored) = (0, 0);
for my $item (@$items) {
    for my $issue (@{ $item->{issues} // [] }) {
        next if $issue->{level} eq 'INFO';
        if ($issue->{level} eq 'WARNING' && $issue->{message} =~ $LENGTH) {
            $ignored++;
            next;
        }
        $findings++;
        my $where = defined $issue->{path} && length $issue->{path} ? " $issue->{path}:" : '';
        print "$item->{type}/$item->{id}: [$issue->{level}]$where $issue->{message}\n";
    }
}
printf "%d item(s) validated, %d finding(s); %d requirement-length warning(s) ignored\n",
    scalar(@$items), $findings, $ignored;
exit($findings ? 1 : 0);
