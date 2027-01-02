import { useCallback, useState } from 'react';
import Box from '@mui/material/Box';
import Paper from '@mui/material/Paper';
import Typography from '@mui/material/Typography';
import Chip from '@mui/material/Chip';
import IconButton from '@mui/material/IconButton';
import Tooltip from '@mui/material/Tooltip';
import Table from '@mui/material/Table';
import TableBody from '@mui/material/TableBody';
import TableCell from '@mui/material/TableCell';
import TableContainer from '@mui/material/TableContainer';
import TableHead from '@mui/material/TableHead';
import TableRow from '@mui/material/TableRow';
import RefreshIcon from '@mui/icons-material/Refresh';
import { useAutoRefresh } from '../hooks/useAutoRefresh';
import type { ConnectionParams } from '../hooks/useConnectionParams';
import { fetchClusterInfo, type ClusterInfo } from '../lib/cluster';
import ErrorAlert from './ErrorAlert';

interface ClusterPanelProps {
  connectionParams: ConnectionParams;
}

const POLL_INTERVAL_MS = 5000;

export default function ClusterPanel({ connectionParams }: ClusterPanelProps) {
  const [data, setData] = useState<ClusterInfo | null>(null);
  const [loadError, setLoadError] = useState<unknown>(null);

  // Auto-refresh the read-only cluster status. The lib throws on a non-OK
  // response, so a 500 surfaces as a real error and a 404 routes to the "not
  // available" branch.
  const loadCluster = useCallback(async (signal?: AbortSignal) => {
    try {
      const response = await fetchClusterInfo(connectionParams, signal);
      setData(response);
      setLoadError(null);
    } catch (e) {
      if (signal?.aborted) return;
      setLoadError(e);
    }
  }, [connectionParams]);

  useAutoRefresh(loadCluster, { intervalMs: POLL_INTERVAL_MS });

  const refresh = useCallback(() => {
    void loadCluster();
  }, [loadCluster]);

  const members = data?.members ?? [];

  return (
    <Box sx={{ flex: 1, overflow: 'auto', p: 1.5 }}>
      <Box sx={{ display: 'flex', alignItems: 'center', gap: 1, mb: 1.5 }}>
        <Typography variant="subtitle1" sx={{ fontWeight: 700 }}>
          Cluster
        </Typography>
        {data && (
          <Chip
            size="small"
            label={data.clustered ? 'Clustered' : 'Single node'}
            color={data.clustered ? 'success' : 'default'}
            variant="outlined"
          />
        )}
        {data && (
          <Chip
            size="small"
            label={`${data.memberCount} member${data.memberCount === 1 ? '' : 's'}`}
            variant="outlined"
          />
        )}
        <Box sx={{ flex: 1 }} />
        <Tooltip title="Refresh now">
          <IconButton size="small" onClick={refresh} aria-label="Refresh cluster">
            <RefreshIcon fontSize="small" />
          </IconButton>
        </Tooltip>
      </Box>

      <Typography variant="body2" color="text.secondary" sx={{ mb: 1.5 }}>
        Shows the state-backend cluster this MockServer node participates in. A standalone server reports a single local node.
      </Typography>

      {loadError != null && (
        <ErrorAlert
          error={loadError}
          title="Could Not Load Cluster Status"
          unavailable={{
            title: 'Cluster Status Not Available',
            message: 'The connected server does not expose cluster status. This feature requires a newer version of MockServer.',
          }}
          sx={{ mb: 1.5 }}
          action={<IconButton color="inherit" size="small" onClick={refresh} aria-label="Retry"><RefreshIcon fontSize="small" /></IconButton>}
        />
      )}

      {data && (
        <Paper variant="outlined" sx={{ p: 1.25, mb: 1.5 }}>
          <Box sx={{ display: 'flex', flexWrap: 'wrap', gap: 3 }}>
            <Box>
              <Typography variant="caption" color="text.secondary" sx={{ display: 'block' }}>
                Node ID
              </Typography>
              <Typography variant="body2" sx={{ fontFamily: 'monospace' }}>
                {data.nodeId}
              </Typography>
            </Box>
            <Box>
              <Typography variant="caption" color="text.secondary" sx={{ display: 'block' }}>
                Coordinator
              </Typography>
              <Typography variant="body2" sx={{ fontFamily: 'monospace' }}>
                {data.coordinator}
              </Typography>
            </Box>
            {data.clusterName && (
              <Box>
                <Typography variant="caption" color="text.secondary" sx={{ display: 'block' }}>
                  Cluster name
                </Typography>
                <Typography variant="body2" sx={{ fontFamily: 'monospace' }}>
                  {data.clusterName}
                </Typography>
              </Box>
            )}
          </Box>
        </Paper>
      )}

      <Paper variant="outlined" sx={{ p: 1.25 }}>
        {members.length === 0 ? (
          <Typography variant="body2" color="text.secondary" sx={{ p: 2, textAlign: 'center' }}>
            {data ? 'No cluster members reported.' : 'Loading cluster status…'}
          </Typography>
        ) : (
          <TableContainer>
            <Table size="small">
              <TableHead>
                <TableRow>
                  <TableCell>Member ID</TableCell>
                  <TableCell>Role</TableCell>
                  <TableCell>This node</TableCell>
                </TableRow>
              </TableHead>
              <TableBody>
                {members.map((member) => (
                  <TableRow key={member.id}>
                    <TableCell>
                      <Typography variant="caption" sx={{ fontFamily: 'monospace' }}>
                        {member.id}
                      </Typography>
                    </TableCell>
                    <TableCell>
                      <Chip
                        size="small"
                        label={member.coordinator ? 'Coordinator' : 'Member'}
                        color={member.coordinator ? 'primary' : 'default'}
                        variant="outlined"
                        sx={{ height: 20, fontSize: '0.65rem' }}
                      />
                    </TableCell>
                    <TableCell>
                      {member.local && (
                        <Chip
                          size="small"
                          label="Local"
                          color="info"
                          variant="outlined"
                          sx={{ height: 20, fontSize: '0.65rem' }}
                        />
                      )}
                    </TableCell>
                  </TableRow>
                ))}
              </TableBody>
            </Table>
          </TableContainer>
        )}
      </Paper>
    </Box>
  );
}
