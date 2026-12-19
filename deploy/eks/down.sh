#!/usr/bin/env bash
# Removes everything up.sh made, in the order that leaves nothing behind: the workloads, then the
# filesystem, then the nodes, then the control plane, then the roles.
#
#   deploy/eks/down.sh
set -uo pipefail
CLUSTER=${CLUSTER:-theharness}
REGION=${REGION:-ap-south-1}
say() { echo "== $*"; }

say "helm releases and namespace"
helm uninstall theharness -n theharness 2>/dev/null
kubectl delete namespace theharness --wait=false 2>/dev/null
kubectl delete storageclass efs-rwx 2>/dev/null

say "EFS"
FS=$(aws efs describe-file-systems --region "$REGION" \
  --query "FileSystems[?Tags[?Key=='Name'&&Value=='theharness']].FileSystemId | [0]" --output text 2>/dev/null)
if [ -n "${FS:-}" ] && [ "$FS" != "None" ]; then
  for mt in $(aws efs describe-mount-targets --region "$REGION" --file-system-id "$FS" \
        --query 'MountTargets[].MountTargetId' --output text 2>/dev/null); do
    aws efs delete-mount-target --region "$REGION" --mount-target-id "$mt" && echo "  mount target $mt deleted"
  done
  sleep 45
  aws efs delete-file-system --region "$REGION" --file-system-id "$FS" && echo "  filesystem $FS deleted"
fi
EFS_SG=$(aws ec2 describe-security-groups --region "$REGION" \
  --filters Name=group-name,Values=theharness-efs --query 'SecurityGroups[0].GroupId' --output text 2>/dev/null)
if [ -n "${EFS_SG:-}" ] && [ "$EFS_SG" != "None" ]; then
  aws ec2 delete-security-group --region "$REGION" --group-id "$EFS_SG" && echo "  security group deleted"
fi

say "node group"
if aws eks list-nodegroups --region "$REGION" --cluster-name "$CLUSTER" --query 'nodegroups[0]' --output text 2>/dev/null | grep -qv '^None$'; then
  aws eks delete-nodegroup --region "$REGION" --cluster-name "$CLUSTER" --nodegroup-name main \
    --query 'nodegroup.status' --output text
fi

say "control plane (after the node group is gone)"
for i in $(seq 1 40); do
  state=$(aws eks describe-cluster --region "$REGION" --name "$CLUSTER" --query 'cluster.status' --output text 2>/dev/null || echo MISSING)
  [ "$state" = "MISSING" ] && break
  ng=$(aws eks list-nodegroups --region "$REGION" --cluster-name "$CLUSTER" --query 'nodegroups[0]' --output text 2>/dev/null)
  if [ "$ng" = "None" ] || [ -z "$ng" ]; then
    aws eks delete-cluster --region "$REGION" --name "$CLUSTER" >/dev/null 2>&1 && echo "  delete requested"
    break
  fi
  sleep 15
done

say "roles"
for role in theharness-eks-node theharness-eks-cluster; do
  for policy in $(aws iam list-attached-role-policies --role-name "$role" --query 'AttachedPolicies[].PolicyArn' --output text 2>/dev/null); do
    aws iam detach-role-policy --role-name "$role" --policy-arn "$policy"
  done
  aws iam delete-role --role-name "$role" 2>/dev/null && echo "  role $role deleted"
done

say "what is left"
aws eks list-clusters --region "$REGION" --output text
aws ec2 describe-instances --region "$REGION" --filters Name=instance-state-name,Values=pending,running \
  --query 'Reservations[].Instances[].[InstanceId,InstanceType,Tags[?Key==`Name`]|[0].Value]' --output text
